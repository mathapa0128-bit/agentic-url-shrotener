package com.manoj.urlshortener.orchestration.engine;

import java.time.Instant;

/**
 * A record of a single agent invocation made while executing one workflow node,
 * including whether it used the node's fallback agent and when it ran.
 */
public record AttemptRecord(
		int attemptNumber,
		String agentName,
		boolean usedFallback,
		boolean succeeded,
		String failureReason,
		Instant startedAt,
		Instant endedAt) {

	public AttemptRecord {
		if (attemptNumber < 1) {
			throw new IllegalArgumentException("attemptNumber must be >= 1, was " + attemptNumber);
		}
		if (agentName == null || agentName.isBlank()) {
			throw new IllegalArgumentException("agentName must not be blank");
		}
		if (startedAt == null) {
			throw new IllegalArgumentException("startedAt must not be null");
		}
		if (endedAt == null) {
			throw new IllegalArgumentException("endedAt must not be null");
		}
	}
}
