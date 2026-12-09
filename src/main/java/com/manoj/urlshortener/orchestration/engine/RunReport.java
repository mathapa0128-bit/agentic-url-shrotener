package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.model.NodeState;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The outcome of a full {@link WorkflowCoordinator#run} invocation: the overall status,
 * every node's final state, the {@link NodeOutcome} produced by each node that actually
 * executed (nodes skipped by cascade without ever being dispatched are absent), and the
 * artifacts available at the end of the run. Node maps keep the order they were given
 * (topological) and artifacts are sorted by id, so saved runs are deterministic.
 */
public record RunReport(RunStatus status, Map<String, NodeState> finalStates, Map<String, NodeOutcome> outcomes,
						Map<String, Artifact> artifacts) {

	public RunReport {
		Objects.requireNonNull(status, "status must not be null");
		finalStates = finalStates == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(finalStates));
		outcomes = outcomes == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(outcomes));
		artifacts = artifacts == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(artifacts));
	}
}