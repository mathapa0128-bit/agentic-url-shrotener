package com.manoj.urlshortener.orchestration.metrics;

import com.manoj.urlshortener.orchestration.model.NodeState;

import java.time.Duration;

/**
 * What happened to one node. {@code attempts} counts agent invocations (zero for a node that never
 * ran), {@code retries} is every attempt after the first, and {@code duration} is from the node
 * first running to its outcome (zero if either moment is missing).
 */
public record NodeMetrics(String nodeId, NodeState finalState, int attempts, int retries, boolean usedFallback,
		Duration duration) {

	public NodeMetrics {
		if (nodeId == null || nodeId.isBlank()) {
			throw new IllegalArgumentException("nodeId must not be blank");
		}
		if (finalState == null) {
			throw new IllegalArgumentException("finalState must not be null");
		}
		if (attempts < 0 || retries < 0) {
			throw new IllegalArgumentException("attempts and retries must not be negative");
		}
		duration = duration == null ? Duration.ZERO : duration;
	}
}
