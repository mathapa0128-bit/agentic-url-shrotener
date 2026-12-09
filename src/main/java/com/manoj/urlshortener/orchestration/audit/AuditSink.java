package com.manoj.urlshortener.orchestration.audit;

import java.util.Map;

/**
 * Records audit events for a workflow run. Implementations are responsible for assigning
 * sequence numbers and chaining hashes.
 */
public interface AuditSink {

	AuditEvent record(String runId, String nodeId, AuditEventType type, String actor, Map<String, String> details);
}
