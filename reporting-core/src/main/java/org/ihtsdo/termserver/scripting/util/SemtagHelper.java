package org.ihtsdo.termserver.scripting.util;

import org.ihtsdo.otf.exception.TermServerScriptException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Knows the valid English semantic tags and their translations, read from
 * resources/semantic-tag-translations-&lt;lang&gt;.tsv when instantiated.
 * Column 1 holds the English semtag and column 2 its translation, either of which may be empty
 * where a semtag has no counterpart in the other language. Semtags may be given with or without brackets.
 */
public class SemtagHelper {

	private static final Logger LOGGER = LoggerFactory.getLogger(SemtagHelper.class);

	public static final String ENGLISH = "en";
	private static final String[] TRANSLATED_LANGUAGES = { "nl" };
	private static final String FILE_NAME_TEMPLATE = "resources/semantic-tag-translations-%s.tsv";
	private static final String TAB = "\t";

	private final Set<String> englishSemtags = new HashSet<>();
	private final Map<String, Set<String>> translatedSemtagsByLanguage = new HashMap<>();
	private final Map<String, Map<String, String>> translationByEnglishByLanguage = new HashMap<>();

	public SemtagHelper() throws TermServerScriptException {
		for (String langCode : TRANSLATED_LANGUAGES) {
			loadTranslations(langCode);
		}
	}

	private void loadTranslations(String langCode) throws TermServerScriptException {
		String fileName = String.format(FILE_NAME_TEMPLATE, langCode);
		Set<String> translatedSemtags = new HashSet<>();
		Map<String, String> translationByEnglish = new HashMap<>();
		try {
			List<String> lines = Files.readAllLines(Path.of(fileName), StandardCharsets.UTF_8);
			//Skip the header row
			for (String line : lines.subList(1, lines.size())) {
				String[] columns = line.split(TAB, -1);
				String english = normalise(columns[0]);
				String translated = columns.length > 1 ? normalise(columns[1]) : "";
				if (!english.isEmpty()) {
					englishSemtags.add(english);
				}
				if (!translated.isEmpty()) {
					translatedSemtags.add(translated);
				}
				if (!english.isEmpty() && !translated.isEmpty()) {
					translationByEnglish.put(english, translated);
				}
			}
		} catch (IOException | IndexOutOfBoundsException e) {
			throw new TermServerScriptException("Unable to read " + fileName, e);
		}
		translatedSemtagsByLanguage.put(langCode, translatedSemtags);
		translationByEnglishByLanguage.put(langCode, translationByEnglish);
		LOGGER.info("Loaded {} '{}' semantic tags, {} with an English translation, from {}",
				translatedSemtags.size(), langCode, translationByEnglish.size(), fileName);
	}

	public boolean isKnownSemtag(String semtag) {
		return isKnownSemtag(semtag, ENGLISH);
	}

	public boolean isKnownSemtag(String semtag, String langCode) {
		if (semtag == null) {
			return false;
		}
		if (ENGLISH.equals(langCode)) {
			return englishSemtags.contains(normalise(semtag));
		}
		return getTranslatedSemtags(langCode).contains(normalise(semtag));
	}

	/**
	 * @return the translation of the English semtag, without brackets, or null if the file gives none
	 */
	public String getTranslation(String englishSemtag, String langCode) {
		if (englishSemtag == null) {
			return null;
		}
		return getTranslationByEnglish(langCode).get(normalise(englishSemtag));
	}

	public boolean isTranslationOf(String translatedSemtag, String englishSemtag, String langCode) {
		String expected = getTranslation(englishSemtag, langCode);
		return expected != null && translatedSemtag != null && expected.equals(normalise(translatedSemtag));
	}

	public boolean supportsLanguage(String langCode) {
		return ENGLISH.equals(langCode) || translatedSemtagsByLanguage.containsKey(langCode);
	}

	/**
	 * @return the language codes (other than English) that semantic tag translations were loaded for
	 */
	public Set<String> getTranslatedLanguages() {
		return Collections.unmodifiableSet(translatedSemtagsByLanguage.keySet());
	}

	private Set<String> getTranslatedSemtags(String langCode) {
		return translatedSemtagsByLanguage.getOrDefault(langCode, Collections.emptySet());
	}

	private Map<String, String> getTranslationByEnglish(String langCode) {
		return translationByEnglishByLanguage.getOrDefault(langCode, Collections.emptyMap());
	}

	private static String normalise(String semtag) {
		String trimmed = semtag.trim();
		if (trimmed.startsWith("(") && trimmed.endsWith(")")) {
			trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
		}
		return trimmed;
	}
}
