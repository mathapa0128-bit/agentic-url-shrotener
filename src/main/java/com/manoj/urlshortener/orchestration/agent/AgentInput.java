package com.manoj.urlshortener.orchestration.agent;

import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.policy.AgentWorkspace;

import java.util.Map;

/**
 * The input handed to an {@link Agent} when executing a single workflow node: the
 * node's id, the artifacts produced by its predecessors, keyed by their id, and, when the run has
 * a workspace, the {@link AgentWorkspace} the agent may read and write through. The workspace is
 * null for runs without one.
 */
public record AgentInput(String nodeId, Map<String, Artifact> inputs, AgentWorkspace workspace) {

	public AgentInput(String nodeId, Map<String, Artifact> inputs) {
		this(nodeId, inputs, null);
	}

	public AgentInput {
		if (nodeId == null || nodeId.isBlank()) {
			throw new IllegalArgumentException("nodeId must not be blank");
		}
		inputs = inputs == null ? Map.of() : Map.copyOf(inputs);
	}

	public AgentInput withWorkspace(AgentWorkspace workspace) {
		return new AgentInput(nodeId, inputs, workspace);
	}
}
