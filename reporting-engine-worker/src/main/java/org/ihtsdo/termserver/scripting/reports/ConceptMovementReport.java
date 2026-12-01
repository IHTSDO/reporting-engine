package org.ihtsdo.termserver.scripting.reports;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.otf.rest.client.terminologyserver.pojo.Component;
import org.ihtsdo.termserver.scripting.GraphLoader;
import org.ihtsdo.termserver.scripting.ReportClass;
import org.ihtsdo.termserver.scripting.TermServerScript;
import org.ihtsdo.termserver.scripting.domain.Concept;
import org.ihtsdo.termserver.scripting.util.HighUsageHelper;
import org.ihtsdo.termserver.scripting.util.SnomedUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.snomed.otf.scheduler.domain.*;
import org.snomed.otf.scheduler.domain.Job.ProductionStatus;
import org.snomed.otf.script.dao.ReportSheetManager;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;

/*
 * RP-1023
 * Loads in a categorised set of ECL queries and compares the results against
 * the previous release to determine any movement of concepts, such as 
 * when modelling has changed in a particular subhierarchy.
 */
public class ConceptMovementReport extends TermServerReport implements ReportClass {

	private static final Logger LOGGER = LoggerFactory.getLogger(ConceptMovementReport.class);

	enum DetailLevel { NONE, HIGH_USAGE_MOVED_OUT_ONLY, MOVED_OUT_ONLY, ALL_HIGH_USAGE, ALL }

	private static final String ORGANIZATION_STR = "Organization";
	private static final String GIT_HUB_PROJECT = "content-movement-testing";
	private static final String GIT_HUB_URL = "https://github.com/IHTSDO/" + GIT_HUB_PROJECT + ".git";
	//Cloned one level up from the working directory, so it sits beside the worker rather than inside it
	private static final Path LOCAL_REPO = Paths.get("..", GIT_HUB_PROJECT);
	private static final String JSON_EXTENSION = ".json";
	private static final long GIT_TIMEOUT_MINUTES = 5;
	private static final String DUE_TO = " due to: ";

	private String currentReleaseBranch;
	private String previousReleaseBranch;

	private String organization;
	private OrganizationConfig organizationConfig;
	private List<String> importErrors = new ArrayList<>();

	//One high usage list serves every organization: popular concepts are popular everywhere, and it only modifies the score
	private HighUsageHelper highUsageHelper;
	
	public static void main(String[] args) throws TermServerScriptException {
		TermServerScript.run(ConceptMovementReport.class, args, null);
	}

	@Override
	public void init (JobRun run) throws TermServerScriptException {
		ReportSheetManager.setTargetFolderId(GFOLDER_THIRD_PARTY);
		GraphLoader.getGraphLoader().setRecordPreviousState(true);
		super.init(run);
		headers="Category, Name, Description, Production Status, Tags";
		additionalReportColumns="";
		
		//No point in forming a snapshot in memory if we can't recover the config from GitHub
		//So let's do that up front.  Locally, it also tells us which organizations we can offer
		syncEclRepository();

		organization = run.getParamValue(ORGANIZATION_STR);
		if (getApplicationContext() == null) {
			//Running locally, so ask for what the JMS request would normally supply
			organization = askOrganization(organization);
		}
		if (organization == null || organization.isBlank()) {
			throw new TermServerScriptException(ORGANIZATION_STR + " parameter is required");
		}
		LOGGER.info("Organization '{}'", organization);
		organizationConfig = loadOrganizationConfig(organization);

		String prevRelease = project.getMetadata().getPreviousRelease();
		currentReleaseBranch = "MAIN";
		previousReleaseBranch = "MAIN/" + SnomedUtils.formatReleaseDate(prevRelease);

		highUsageHelper = HighUsageHelper.get();

		summaryTabIdx = PRIMARY_REPORT;
	}
	
	@Override
	public void postInit() throws TermServerScriptException {
		List<String> columnHeadings = new ArrayList<>();
		List<String> tabNames = new ArrayList<>();
		generateTabNamesAndColumnHeadings(tabNames, columnHeadings);
		super.postInit(tabNames.toArray(new String[0]), columnHeadings.toArray(new String[0]));

		for (String error : importErrors) {
			report (PRIMARY_REPORT, error);
		}
	}

	private void generateTabNamesAndColumnHeadings(List<String> tabNames, List<String> columnHeadings) {
		//The first couple of tabs for summary and created/inactivated concepts are constant
		tabNames.add("Summary");
		columnHeadings.add("Category, Item, Count");

		tabNames.add("New and Inactivated");
		columnHeadings.add("SCTID, FSN, SemTag, Action");

		//Then we have a tab for each category
		for (EclCategory category : organizationConfig.categories) {
			tabNames.add(category.categoryName);
			columnHeadings.add("ECL Name, Concept, Newly Created, Inactivated, Moved Out, Moved In");
		}
	}

	@Override
	public Job getJob() {
		JobParameters params = new JobParameters()
				.add(ORGANIZATION_STR).withType(JobParameter.Type.STRING).withMandatory()
				.build();
		return new Job()
				.withCategory(new JobCategory(JobType.REPORT, JobCategory.ADHOC_QUERIES))
				.withName("Concept Movement Report")
				.withDescription(
						"This report runs a set of ECL queries taken from the GitHub project " + GIT_HUB_PROJECT
								+ " and compares the results against the previous release to determine any movement of concepts, such as "
								+ "when modelling has changed in a particular subhierarchy. ")
				.withProductionStatus(ProductionStatus.PROD_READY)
				.withTag(INT)
				.withTag(MS)
				.withParameters(params)
				.build();
	}

	@Override
	public void runJob() throws TermServerScriptException {
		int reportOutputTab = SECONDARY_REPORT;
		listNewAndInactivatedConcepts(reportOutputTab);

		for (EclCategory category : organizationConfig.categories) {
			reportOutputTab++;
			if (category.queries.isEmpty()) {
				report(reportOutputTab, "No ECL queries configured for this category");
			} else {
				for (EclQueryConfig eclQueryConfig : category.queries) {
					runEcl(eclQueryConfig, reportOutputTab);
				}
			}
		}
	}

	private void listNewAndInactivatedConcepts(int tabIdx) throws TermServerScriptException {
		LOGGER.debug("Sorting all concepts");
		List<Concept> allConceptsSorted = gl.getAllConcepts().stream()
				.sorted(SnomedUtils::compareSemTagFSN)
				.toList();
		LOGGER.debug("Sorted");

		for (Concept c : getConceptsNewlyCreated(allConceptsSorted)) {
			incrementSummaryInformation("New Concepts");
			report(tabIdx, c, "Created");
		}

		for (Concept c : getConceptsNewlyInactivated(allConceptsSorted)) {
			incrementSummaryInformation("Inactivated");
			report(tabIdx, c, "Inactivated");
		}
	}

	private List<Concept> getConceptsNewlyCreated(List<Concept> allConceptsSorted) {
		//If it's active, new/changed and doesn't have a previous state, then it's totally new
		return allConceptsSorted.stream()
				.filter(Component::isActiveSafely)
				.filter(this::isNewConcept)
				.toList();
	}

	private List<Concept> getConceptsNewlyInactivated(List<Concept> allConceptsSorted) {
		return allConceptsSorted.stream()
				.filter(Component::isNewOrChangedSinceLastRelease)
				.filter(c -> !c.isActiveSafely())
				.toList();
	}

	private void runEcl(EclQueryConfig eclQueryConfig, int tabIdx) throws TermServerScriptException {
		try {
			Set<Concept> currentConcepts = new HashSet<>(findConcepts(currentReleaseBranch, eclQueryConfig.ecl));
			Set<Concept> previousConcepts = new HashSet<>(findConcepts(previousReleaseBranch, eclQueryConfig.ecl));
			MovementCollections movementCollections = calculateMovmentCollections(currentConcepts, previousConcepts);
			determineHighUsageConcepts(movementCollections);

			//Are we reporting this ECL via summary numbers, or with the details?
			reportMovement(tabIdx, eclQueryConfig, currentConcepts.size(), movementCollections);

		} catch (Exception e) {
			report(tabIdx, eclQueryConfig.name + " ecl attempted " + eclQueryConfig.ecl);
			report(tabIdx, eclQueryConfig.name + " failed due to " + e.getMessage());
		}

	}

	private MovementCollections calculateMovmentCollections(Set<Concept> currentConcepts, Set<Concept> previousConcepts) {
		MovementCollections movementCollections = new MovementCollections();
		//Entirely new concepts have changed since the last release, but there was no released state to record
		//(unchanged concepts have no previous state either, but they keep their effective time)
		movementCollections.newConcepts = currentConcepts.stream()
				.filter(c -> !previousConcepts.contains(c))
				.filter(this::isNewConcept)
				.toList();

		//Concepts inactivated, are those that were in the previous set, but are now inactive
		movementCollections.inactivatedConcepts = previousConcepts.stream()
				.filter(c -> !c.isActiveSafely())
				.toList();


		//Concepts moved out are those that were in the previous set, not in the current set, but are still active
		movementCollections.conceptsMovedOut = previousConcepts.stream()
				.filter(c -> !currentConcepts.contains(c))
				.filter(Concept::isActiveSafely)
				.toList();

		//Concepts moved in are existing concepts that were not in the previous set, but are in the current set.
		//Often only their relationships have changed, so the concept itself may have no previous state recorded
		movementCollections.conceptsMovedIn = currentConcepts.stream()
				.filter(c -> !previousConcepts.contains(c))
				.filter(c -> !isNewConcept(c))
				.toList();

		return movementCollections;
	}

	private boolean isNewConcept(Concept c) {
		return c.isNewOrChangedSinceLastRelease() && !c.hasPreviousStateDataRecorded();
	}

	private void determineHighUsageConcepts(MovementCollections mc) {
		mc.highUsageInactivatedConcepts = filterHighUsage(mc.inactivatedConcepts);
		mc.highUsageConceptsMovedOut = filterHighUsage(mc.conceptsMovedOut);
		mc.highUsageConceptsMovedIn = filterHighUsage(mc.conceptsMovedIn);
	}

	private List<Concept> filterHighUsage(Collection<Concept> concepts) {
		return concepts.stream()
				.filter(highUsageHelper::isHighUsage)
				.toList();
	}

	private void reportMovement(int tabIdx, EclQueryConfig eclQueryConfig, int currentSize, MovementCollections mc) throws TermServerScriptException {
		//We will always report the summary counts first
		report(tabIdx, eclQueryConfig.name, currentSize, generateSummaryCounts(mc));
	}

	private String[] generateSummaryCounts(MovementCollections mc) {
		return new String[] {
				mc.getNewConceptCount(),
				mc.getInactivatedConceptCount(),
				mc.getConceptsMovedOutCount(),
				mc.getConceptsMovedInCount()
		};
	}

	private String askOrganization(String suppliedValue) throws TermServerScriptException {
		List<String> available = listSubfolderNames(LOCAL_REPO);
		String defaultValue = suppliedValue;
		if ((defaultValue == null || defaultValue.isBlank()) && available.size() == 1) {
			defaultValue = available.get(0);
		}
		defaultValue = defaultValue == null ? "" : defaultValue;
		print("Available: " + available);
		print(ORGANIZATION_STR + " [" + defaultValue + "]: ");
		String response = STDIN.nextLine().trim();
		return response.isEmpty() ? defaultValue : response;
	}

	private void syncEclRepository() throws TermServerScriptException {
		if (Files.isDirectory(LOCAL_REPO.resolve(".git"))) {
			LOGGER.info("Refreshing ECL repository at {}", LOCAL_REPO.toAbsolutePath().normalize());
			//Nobody edits this copy, so make it match the remote exactly
			runGit("-C", LOCAL_REPO.toString(), "fetch", "--depth", "1", "origin", "HEAD");
			runGit("-C", LOCAL_REPO.toString(), "reset", "--hard", "FETCH_HEAD");
			runGit("-C", LOCAL_REPO.toString(), "clean", "-fdx");
		} else {
			LOGGER.info("Cloning {} into {}", GIT_HUB_URL, LOCAL_REPO.toAbsolutePath().normalize());
			runGit("clone", "--depth", "1", GIT_HUB_URL, LOCAL_REPO.toString());
		}
	}

	private void runGit(String... args) throws TermServerScriptException {
		List<String> command = new ArrayList<>();
		command.add("git");
		command.addAll(Arrays.asList(args));
		String commandStr = String.join(" ", command);
		try {
			Process process = new ProcessBuilder(command)
					.redirectErrorStream(true)
					.start();
			try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
				reader.lines().forEach(line -> LOGGER.info("git: {}", line));
			}
			if (!process.waitFor(GIT_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
				process.destroyForcibly();
				throw new TermServerScriptException("Timed out after " + GIT_TIMEOUT_MINUTES + " minutes: " + commandStr);
			}
			if (process.exitValue() != 0) {
				throw new TermServerScriptException("Failed with exit code " + process.exitValue() + " (see log): " + commandStr);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new TermServerScriptException("Interrupted: " + commandStr, e);
		} catch (IOException e) {
			throw new TermServerScriptException("Unable to run: " + commandStr, e);
		}
	}

	private OrganizationConfig loadOrganizationConfig(String organization) throws TermServerScriptException {
		//Each subfolder of the organization's folder is a category (one tab each),
		//and each JSON file within a category is an ECL query
		Path rootPath = LOCAL_REPO.resolve(organization);
		if (!Files.isDirectory(rootPath)) {
			throw new TermServerScriptException("No folder for organization '" + organization + "' in " + GIT_HUB_PROJECT
					+ ".  Available: " + listSubfolderNames(LOCAL_REPO));
		}

		OrganizationConfig config = new OrganizationConfig();
		config.organization = organization;
		config.categories = new ArrayList<>();
		ObjectMapper objectMapper = new ObjectMapper()
				.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

		LOGGER.info("Loading organization ECL config from {}", rootPath);
		for (Path categoryPath : listSorted(rootPath, Files::isDirectory)) {
			EclCategory category = new EclCategory();
			category.categoryName = categoryPath.getFileName().toString();
			category.queries = new ArrayList<>();
			for (Path file : listSorted(categoryPath, f -> Files.isRegularFile(f) && f.getFileName().toString().endsWith(JSON_EXTENSION))) {
				loadQuery(objectMapper, file, category, config);
			}
			config.categories.add(category);
		}

		LOGGER.info("Loaded {} ECL configs in {} categories from {}", config.eclCount, config.categories.size(), rootPath);
		return config;
	}

	private void loadQuery(ObjectMapper objectMapper, Path file, EclCategory category, OrganizationConfig config) {
		try {
			EclQueryConfig queryConfig = objectMapper.readValue(file.toFile(), EclQueryConfig.class);
			if (queryConfig.ecl == null || queryConfig.ecl.isBlank()) {
				importErrors.add("No ECL found in " + file);
				return;
			}
			if (queryConfig.name == null || queryConfig.name.isBlank()) {
				String filename = file.getFileName().toString();
				queryConfig.name = filename.substring(0, filename.length() - JSON_EXTENSION.length());
			}
			category.queries.add(queryConfig);
			config.incrementEclCount();
		} catch (IOException e) {
			importErrors.add("Failed to read query config from " + file + DUE_TO + e.getMessage());
		}
	}

	private List<Path> listSorted(Path folder, Predicate<Path> filter) throws TermServerScriptException {
		try (Stream<Path> paths = Files.list(folder)) {
			return paths.filter(filter)
					.filter(p -> !p.getFileName().toString().startsWith("."))
					.sorted()
					.toList();
		} catch (IOException e) {
			throw new TermServerScriptException("Failed to list " + folder, e);
		}
	}

	private List<String> listSubfolderNames(Path folder) throws TermServerScriptException {
		return listSorted(folder, Files::isDirectory).stream()
				.map(p -> p.getFileName().toString())
				.toList();
	}

	class MovementCollections {
		Collection<Concept> newConcepts;
		Collection<Concept> inactivatedConcepts;
		Collection<Concept> conceptsMovedOut;
		Collection<Concept> conceptsMovedIn;

		Collection<Concept> highUsageInactivatedConcepts;
		Collection<Concept> highUsageConceptsMovedOut;
		Collection<Concept> highUsageConceptsMovedIn;

		public String getNewConceptCount() {
			return formatCount(newConcepts, null);
		}

		public String getInactivatedConceptCount() {
			return formatCount(inactivatedConcepts, highUsageInactivatedConcepts);
		}

		public String getConceptsMovedOutCount() {
			return formatCount(conceptsMovedOut, highUsageConceptsMovedOut);
		}

		public String getConceptsMovedInCount() {
			return formatCount(conceptsMovedIn, highUsageConceptsMovedIn);
		}

		private String formatCount(Collection<Concept> concepts, Collection<Concept> highUsage) {
			StringBuilder sb = new StringBuilder();
			sb.append(concepts.size());
			if (highUsage != null) {
				sb.append(" (");
				sb.append(highUsage.size());
				sb.append(" high usage)");
			}
			return sb.toString();
		}
	}
	
	static class OrganizationConfig {
		String organization;
		List<EclCategory> categories;
		int eclCount = 0;

		public void incrementEclCount() {
			eclCount++;
		}
	}

	static class EclCategory {
		String categoryName;
		List<EclQueryConfig> queries;
	}

	static class EclQueryConfig {
		@JsonProperty("name")
		String name;

		@JsonProperty("ecl")
		String ecl;
		MovementAlertLevels alertLevels;
		DetailLevel detailLevel;
	}

	static class MovementAlertLevels {
		AlertTriggerEffect alertNew;
		AlertTriggerEffect alertInactive;
		AlertTriggerEffect highUsageAlertInactive;
		AlertTriggerEffect alertMovedOut;
		AlertTriggerEffect alertMovedIn;
		AlertTriggerEffect highUsageAlertMovedOut;
		AlertTriggerEffect highUsageAlertMovedIn;

	}

	static class AlertTriggerEffect {
		int triggerCount;
		int setLevel;
	}

}
