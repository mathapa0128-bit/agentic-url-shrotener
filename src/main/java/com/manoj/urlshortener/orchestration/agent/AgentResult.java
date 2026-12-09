package com.manoj.urlshortener.orchestration.agent;

import com.manoj.urlshortener.orchestration.model.Artifact;

import java.util.List;

/**
 * The result of an {@link Agent} executing a workflow node: the artifacts it produced
 * and a human-readable rationale explaining what it did.
 */
public record AgentResult(List<Artifact> outputs, String rationale) {

	public AgentResult {
		if (rationale == null || rationale.isBlank()) {
			throw new IllegalArgumentException("rationale must not be blank");
		}
		outputs = outputs == null ? List.of() : List.copyOf(outputs);
	}
}
