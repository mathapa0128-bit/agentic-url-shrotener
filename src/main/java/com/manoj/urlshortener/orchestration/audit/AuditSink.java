package com.manoj.urlshortener.orchestration.audit;

import java.util.Map;

/**
 * Records audit events for a workflow run. Implementations are responsible for assigning
 * sequence numbers and chaining hashes.
 */
public interface AuditSink {

	AuditEvent record(String runId, String nodeId, AuditEventType type, String actor, Map<String, String> details);

	/**
	 * The hash of the last event recorded for {@code runId}, or the all-zero genesis hash if
	 * nothing was recorded. Saved outside the log, it lets a verifier detect events cut off
	 * from the end of the chain.
	 */
	String headHash(String runId);
}
