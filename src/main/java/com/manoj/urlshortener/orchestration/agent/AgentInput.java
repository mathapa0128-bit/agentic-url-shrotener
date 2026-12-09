package com.manoj.urlshortener.orchestration.agent;

import com.manoj.urlshortener.orchestration.model.Artifact;

import java.util.Map;

/**
 * The input handed to an {@link Agent} when executing a single workflow node: the
 * node's id and the artifacts produced by its predecessors, keyed by their id.
 */
public record AgentInput(String nodeId, Map<String, Artifact> inputs) {

	public AgentInput {
		if (nodeId == null || nodeId.isBlank()) {
			throw new IllegalArgumentException("nodeId must not be blank");
		}
		inputs = inputs == null ? Map.of() : Map.copyOf(inputs);
	}
}
