package org.ihtsdo.termserver.scripting.util;

import com.google.common.io.Files;
import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.termserver.scripting.domain.Concept;
import org.ihtsdo.termserver.scripting.domain.ScriptConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class HighUsageHelper implements ScriptConstants {

	private static final Logger LOGGER = LoggerFactory.getLogger(HighUsageHelper.class);

	private static final String HIGH_USAGE_FILE = "resources/HighVolumeSCTIDs.txt";

	private static HighUsageHelper singleton;

	private final Set<String> highUsageIds = new HashSet<>();

	public static HighUsageHelper get() throws TermServerScriptException {
		if (singleton == null) {
			singleton = new HighUsageHelper();
			singleton.loadHighUsage();
		}
		return singleton;
	}

	private void loadHighUsage() throws TermServerScriptException {
		LOGGER.debug("Loading high usage concepts from {}", HIGH_USAGE_FILE);
		try {
			for (String line : Files.readLines(new File(HIGH_USAGE_FILE), StandardCharsets.UTF_8)) {
				highUsageIds.add(line.split(TAB)[0]);
			}
		} catch (IOException e) {
			throw new TermServerScriptException("Unable to read " + HIGH_USAGE_FILE, e);
		}
		LOGGER.debug("Loaded {} high usage concepts", highUsageIds.size());
	}

	public boolean isHighUsage(Concept c) {
		return highUsageIds.contains(c.getId());
	}
}


