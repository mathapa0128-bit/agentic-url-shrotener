package com.manoj.urlshortener.orchestration.engine;

/**
 * The overall result of a {@link WorkflowCoordinator#run} invocation.
 */
public enum RunStatus {
	SUCCEEDED,
	FAILED,
	INCOMPLETE,
	SAFE_STOPPED
}
