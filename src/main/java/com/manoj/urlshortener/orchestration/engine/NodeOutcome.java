package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.AgentResult;

import java.util.List;

/**
 * The final result of {@link NodeExecutor#execute} for a single workflow node: how it
 * ended up, the agent's result if it succeeded, every attempt that was made, and a
 * human-readable reason for the outcome.
 */
public record NodeOutcome(String nodeId, Status status, AgentResult result, List<AttemptRecord> attempts,
		String reason) {

	public enum Status {
		SUCCEEDED,
		FAILED,
		SKIPPED,
		SAFE_STOPPED
	}

	public NodeOutcome {
		if (nodeId == null || nodeId.isBlank()) {
			throw new IllegalArgumentException("nodeId must not be blank");
		}
		if (status == null) {
			throw new IllegalArgumentException("status must not be null");
		}
		attempts = attempts == null ? List.of() : List.copyOf(attempts);
	}
}
