package com.manoj.urlshortener.orchestration.audit;

/**
 * The kind of event recorded in a workflow's audit trail.
 */
public enum AuditEventType {
	RUN_STARTED,
	NODE_TRANSITION,
	NODE_OUTCOME,
	APPROVAL_DECISION,
	POLICY_DECISION,
	REPLAN,
	RUN_FINISHED
}
