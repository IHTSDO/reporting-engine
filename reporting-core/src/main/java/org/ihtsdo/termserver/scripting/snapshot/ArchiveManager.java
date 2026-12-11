package org.ihtsdo.termserver.scripting.snapshot;

import org.ihtsdo.otf.exception.NotImplementedException;
import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.otf.rest.client.terminologyserver.pojo.Project;
import org.ihtsdo.termserver.scripting.dao.MscDataLoader;
import org.ihtsdo.termserver.scripting.dao.BuildArchiveDataLoader;
import org.ihtsdo.termserver.scripting.domain.Branch;
import org.ihtsdo.termserver.scripting.domain.CodeSystemVersion;
import org.ihtsdo.termserver.scripting.TermServerScript;
import org.ihtsdo.otf.resourcemanager.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.snomed.FileType;
import org.snomed.module.storage.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.File;
import java.net.URI;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Here's the plan.  When ArchiveManager2 is asked to load a snapshot, the caller will pass a snapshot configuration
 * that explains what is needed.  AM2 will compare this to what it has in memory, and if it's compatible, then no work
 * is needed.  But if different data is needed, then we'll go to the MSC to obtain the packages we need.
 */
@Service
public class ArchiveManager {

	private static final Logger LOGGER = LoggerFactory.getLogger(ArchiveManager.class);
	private static ArchiveManager singleton;

	@Autowired(required = false)
	private MscDataLoader archiveDataLoader;

	@Autowired(required = false)
	private BuildArchiveDataLoader buildArchiveDataLoader;

	private ApplicationContext appContext;
	private ModuleStorageCoordinator msc;
	private TBCHelper fileHelper;
	private static boolean systemInitialised = false;

	private ArchiveManager() {
		//Private usage.  Obtain a singleton object via create()
	}

	public static ArchiveManager create() {
		if (singleton == null) {
			singleton = new ArchiveManager();
		}
		return singleton;
	}

	@EventListener(ApplicationReadyEvent.class)
	public void init(ApplicationReadyEvent event) {
		LOGGER.info("ArchiveManager.init: assigning to singleton");
		ArchiveManager.singleton = this;
		appContext = event.getApplicationContext();
		ArchiveManager.setSystemInitialised();
	}

	private static void setSystemInitialised() {
		systemInitialised = true;
	}

	public static boolean isSystemInitialised() {
		return systemInitialised;
	}

	private MscDataLoader getMscDataLoader() throws TermServerScriptException {
		if (archiveDataLoader == null) {
			if (appContext == null) {
				LOGGER.info("No MscDataLoader configured, creating one locally...");
				archiveDataLoader = MscDataLoader.create();
			} else {
				archiveDataLoader = appContext.getBean(MscDataLoader.class);
			}
		}
		return archiveDataLoader;
	}

	private BuildArchiveDataLoader getBuildArchiveDataLoader() throws TermServerScriptException {
		if (buildArchiveDataLoader == null) {
			if (appContext == null) {
				LOGGER.info("No BuildArchiveDataLoader configured, creating one locally...");
				buildArchiveDataLoader = BuildArchiveDataLoader.create();
			} else {
				buildArchiveDataLoader = appContext.getBean(BuildArchiveDataLoader.class);
			}
		}
		return buildArchiveDataLoader;
	}

	private ModuleStorageCoordinator getModuleStorageCoordinator(TermServerScript ts) throws TermServerScriptException {
		if (msc == null) {
			ResourceManager resourceManager = getMscDataLoader().getS3Manager().getResourceManager();
			msc = ModuleStorageCoordinator.create(ts.getEnv(), resourceManager);
		}
		return msc;
	}

	public void loadSnapshot(TermServerScript ts, SnapshotConfiguration config) throws TermServerScriptException {
		fileHelper = new TBCHelper(ts);
		switch (config.getSnapshotSourceType()) {
			case PROJECT, BRANCH_PATH -> loadFromBranchPath(ts, config);
			case PUBLISHED_ARCHIVE -> loadFromPublishedArchive(ts, config);
			case BUILD_ARCHIVE -> loadFromBuildArchive(ts, config);
			case CODE_SYSTEM_VERSION -> loadFromCodeSystemVersion(ts, config);
		}
	}

	private void loadFromBranchPath(TermServerScript ts, SnapshotConfiguration config) throws TermServerScriptException {
		//Obtain a delta, pass that to Module Storage Coordinator so it can tell us what we need to load
		try {
			File delta = fileHelper.getExportedDelta(config);
			CurrentPreviousModuleMetadataPair moduleMetadataPair = getModuleStorageCoordinator(ts).getCurrentAndPreviousMetadata(delta, true);
			constructSnapshotInMemory(ts, moduleMetadataPair);
		} catch (ModuleStorageCoordinatorException e) {
			throw new TermServerScriptException("Unable to obtain delta for " + ts.getSnapshotConfiguration(), e);
		}
	}

	/**
	 * Checks, without downloading any packages, that the published packages needed to construct the snapshot
	 * for a branch are available.  Only the (small) delta is exported.
	 * @return a description of each package that cannot be found - empty if all are available
	 */
	public List<String> findMissingPackages(TermServerScript ts, SnapshotConfiguration config) throws TermServerScriptException {
		fileHelper = new TBCHelper(ts);
		try {
			File delta = fileHelper.getExportedDelta(config);
			return getModuleStorageCoordinator(ts).findMissingPackages(delta);
		} catch (ModuleStorageCoordinatorException e) {
			throw new TermServerScriptException("Unable to check packages needed for " + config, e);
		}
	}

	/**
	 * Returns the MSC metadata (including dependencies) for a published package, or empty if the MSC does not know it
	 */
	public Optional<ModuleMetadata> findPublishedPackageMetadata(TermServerScript ts, String packageName) {
		try {
			return Optional.of(getModuleStorageCoordinator(ts).findPackageOrThrow(packageName, false));
		} catch (TermServerScriptException | ModuleStorageCoordinatorException e) {
			LOGGER.info("No MSC metadata found for {}: {}", packageName, e.getMessage());
			return Optional.empty();
		}
	}

	private void loadFromPublishedArchive(TermServerScript ts, SnapshotConfiguration config) throws TermServerScriptException {
		//In this situation, the MSC call tells us if we also need to load one or more dependencies
		if (msc == null) {
			getModuleStorageCoordinator(ts);
		}

		try {
			ModuleMetadata moduleMetadata = getModuleMetadata(config);

			if (moduleMetadata == null) {
				moduleMetadata = msc.findPackageOrThrow(config.getSource(), true);
			}
			constructSnapshotInMemory(ts,  moduleMetadata);
		} catch (ModuleStorageCoordinatorException.ResourceNotFoundException e) {
			//Not a package the MSC knows about, so rely on the user to have told us any dependencies
			loadUnregisteredArchive(ts, config);
		} catch (ModuleStorageCoordinatorException e) {
			throw new TermServerScriptException("Unable to obtain published archive for " + ts.getSnapshotConfiguration(), e);
		}
	}

	private void loadUnregisteredArchive(TermServerScript ts, SnapshotConfiguration config) throws TermServerScriptException {
		LOGGER.warn("{} is not known to the MSC, loading user specified dependencies: {}", config.getSource(), ts.getDependencyArchives());
		ArchiveImporter archiveImporter = new ArchiveImporter(ts.getGraphLoader(), config);
		if (ts.getDependencyArchives() != null) {
			for (String dependency : ts.getDependencyArchives()) {
				archiveImporter.loadArchive(new File("releases/" + dependency), FileType.SNAPSHOT, true);
			}
		}
		archiveImporter.loadArchive(fileHelper.getPublishedArchive(config), FileType.SNAPSHOT, true);
	}

	private ModuleMetadata getModuleMetadata(SnapshotConfiguration config) throws ModuleStorageCoordinatorException {
		try {
			//Do we already have this file locally?
			File archive = fileHelper.getPublishedArchive(config);
			return msc.getMetadata(archive);
		} catch (TermServerScriptException e) {
			//We'll allow the to return null and use the fallback
		}
		return null;
	}

	private void loadFromBuildArchive(TermServerScript ts, SnapshotConfiguration config) throws TermServerScriptException {
		try {
			//In this situation, the MSC call tells us if we also need to load one or more dependencies
			if (msc == null) {
				getModuleStorageCoordinator(ts);
			}

			File archive = getPublishedArchive(config);
			ModuleMetadata moduleMetadata = msc.getMetadata(archive, true);

			constructSnapshotInMemory(ts, moduleMetadata);
		} catch (TermServerScriptException | ModuleStorageCoordinatorException e) {
			throw new TermServerScriptException("Unable to obtain build archive for " + ts.getSnapshotConfiguration(), e);
		}
	}

	private File getPublishedArchive(SnapshotConfiguration config) throws TermServerScriptException {
		File archive;
		try {
			//Do we already have this file locally?
			archive = fileHelper.getPublishedArchive(config);
		} catch (TermServerScriptException e) {
			getBuildArchiveDataLoader().download(new File(config.getSource()));
			archive = fileHelper.getPublishedArchive(config);
		}
		return archive;
	}

	private void loadFromCodeSystemVersion(TermServerScript ts, SnapshotConfiguration config) throws TermServerScriptException {
		try {
			URI codeSystemVersionURI = URI.create(config.getSource());
			ModuleMetadata moduleMetadata = getModuleStorageCoordinator(ts).getMetadata(codeSystemVersionURI);
			constructSnapshotInMemory(ts, moduleMetadata);
			throw new NotImplementedException();
		} catch (ModuleStorageCoordinatorException e) {
			throw new TermServerScriptException("Unable to obtain code system version for " + ts.getSnapshotConfiguration(), e);
		}
	}

	private void constructSnapshotInMemory(TermServerScript ts, CurrentPreviousModuleMetadataPair moduleMetadataPair) throws TermServerScriptException {
		ArchiveImporter archiveImporter = new ArchiveImporter(ts.getGraphLoader(), ts.getSnapshotConfiguration());
		//First, load the dependencies (perhaps none for an Edition package)
		for (ModuleMetadata dependency : moduleMetadataPair.getCurrentRelease().getDependencies()) {
			archiveImporter.loadArchive(dependency.getFile(), FileType.SNAPSHOT, true);
		}

		//Now the previous package - or warn if it does not exist
		if (moduleMetadataPair.getPreviousRelease() == null) {
			LOGGER.warn("No previous release found for {}, assuming first time release", ts.getSnapshotConfiguration().getSource());
		} else {
			archiveImporter.loadArchive(moduleMetadataPair.getPreviousRelease().getFile(), FileType.SNAPSHOT, true);
		}
		
		//And finally the delta, if provided
		archiveImporter.loadArchive(moduleMetadataPair.getCurrentRelease().getFile(), FileType.DELTA, false);
	}

	//Now for a published archive, we don't need the previous release, just the dependencies
	private void constructSnapshotInMemory(TermServerScript ts, ModuleMetadata moduleMetadata) throws TermServerScriptException, ModuleStorageCoordinatorException {
		ArchiveImporter archiveImporter = new ArchiveImporter(ts.getGraphLoader(), ts.getSnapshotConfiguration());
		//First, load the dependencies (perhaps none for an Edition package)
		for (ModuleMetadata dependency : moduleMetadata.getDependencies()) {
			if (dependency.getFile() == null) {
				getModuleStorageCoordinator(ts).addFileLocally(dependency);
			}
			archiveImporter.loadArchive(dependency.getFile(), FileType.SNAPSHOT, true);
		}
		//Now the previous package
		archiveImporter.loadArchive(moduleMetadata.getFile(), FileType.SNAPSHOT, true);
	}

	public String getPreviousBranch() {
		throw new NotImplementedException();
	}

	public String getPreviousPreviousBranch(TermServerScript ts, Project project) throws TermServerScriptException {
		Branch branch = loadBranch(ts, project);
		String previousRelease = branch.getMetadata().getPreviousRelease();
		String codeSystem = extractCodeSystemFromBranch(branch);
		try {
			List<CodeSystemVersion> codeSystems = ts.getTSClient().getCodeSystemVersions(codeSystem);
			List<CodeSystemVersion> releases = codeSystems.stream()
					.sorted(Comparator.comparing(CodeSystemVersion::getEffectiveDate).reversed())
					.toList();
			if (releases.size() < 2) {
				throw new TermServerScriptException("Less than 2 previous releases detected");
			}
			if (!releases.get(0).getEffectiveDate().toString().equals(previousRelease)) {
				LOGGER.warn("Check here - unexpected previous release: {} expected {}", releases.get(0).getEffectiveDate(), previousRelease);
			}
			return releases.get(1).getBranchPath();
		} catch (Exception e) {
			throw new TermServerScriptException("Failed to recover child branches due to " + e.getMessage(), e);
		}
	}

	private Branch loadBranch(TermServerScript ts, Project project) throws TermServerScriptException {
		String branchPath = project.getBranchPath();
		try {
			Branch branch = ts.getTSClient().getBranch(branchPath);
			if (branch == null) {
				throw new TermServerScriptException("Unable to find branch: '" + branchPath + "'");
			}
			while (branch.getMetadata() == null || branch.getMetadata().getPreviousRelease() == null) {
				if (branchPath.equals("MAIN")) {
					throw new TermServerScriptException("Metadata missing in MAIN");
				}
				int lastSlash = branchPath.lastIndexOf("/");
				branchPath = (lastSlash == -1) ? branchPath : branchPath.substring(0, lastSlash);
				Branch parent = loadBranch(ts, new Project().withBranchPath(branchPath));
				branch.setMetadata(parent.getMetadata());
			}
			return branch;
		} catch (Exception e) {
			throw new TermServerScriptException("Failed to recover branch " + branchPath + " due to " + e.getMessage(), e);
		}
	}

	private String extractCodeSystemFromBranch(Branch branch) {
		String codeSystem = "SNOMEDCT";
		if (branch.getPath().contains(codeSystem)) {
			String[] branchParts = branch.getPath().split("/");
			if (branchParts.length > 1 && branchParts[1].startsWith(codeSystem)) {
				codeSystem = branchParts[1];
			}
		}
		return codeSystem;
	}

}
