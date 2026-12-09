package com.manoj.urlshortener.orchestration.model;

/**
 * Lifecycle states of a single node within a {@link WorkflowDefinition} execution.
 */
public enum NodeState {
	PENDING,
	READY,
	RUNNING,
	AWAITING_APPROVAL,
	SUCCEEDED,
	FAILED,
	RETRYING,
	ROLLED_BACK,
	SKIPPED,
	SAFE_STOPPED
}
