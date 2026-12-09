package com.manoj.urlshortener.orchestration.approval;

import java.time.Instant;

/** A node that is waiting for a human decision. */
public record PendingApproval(String runId, String nodeId, String reason, Instant requestedAt) {

	public PendingApproval {
		if (runId == null || runId.isBlank()) {
			throw new IllegalArgumentException("runId must not be blank");
		}
		if (nodeId == null || nodeId.isBlank()) {
			throw new IllegalArgumentException("nodeId must not be blank");
		}
		if (reason == null || reason.isBlank()) {
			throw new IllegalArgumentException("reason must not be blank");
		}
		if (requestedAt == null) {
			throw new IllegalArgumentException("requestedAt must not be null");
		}
	}
}
