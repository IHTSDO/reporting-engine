package org.ihtsdo.termserver.scripting.domain;

public class ExecutionOptions {

	public static final ExecutionOptions DEFAULT = new ExecutionOptions();

	boolean doSnapshotImport = true;
	boolean doIntegrityChecking = true;
	boolean importAllRefsets = false;
	boolean drivenByInputFile = false;
	boolean projectRequired = true;

	/**
	 * For scripts that don't work on a project, eg ones that only call other services.  The user isn't asked for a
	 * project, and MAIN is used unless one is given with -p
	 */
	public ExecutionOptions withNoProjectRequired() {
		projectRequired = false;
		return this;
	}

	public boolean isProjectRequired() {
		return projectRequired;
	}

	public boolean isSnapshotImport() {
		return doSnapshotImport;
	}

	public ExecutionOptions withNoSnapshotImport() {
		doSnapshotImport = false;
		return this;
	}

	public ExecutionOptions withNoIntegrityChecking() {
		doIntegrityChecking = false;
		return this;
	}

	public ExecutionOptions withImportAllRefsets() {
		importAllRefsets = true;
		return this;
	}

	public ExecutionOptions withDrivenByInputFile() {
		drivenByInputFile = true;
		return this;
	}

	public boolean isIntegrityChecking() {
		return doIntegrityChecking;
	}

	public boolean isImportAllRefsets() {
		return importAllRefsets;
	}

	public boolean isDrivenByInputFile() {
		return drivenByInputFile;
	}
}
