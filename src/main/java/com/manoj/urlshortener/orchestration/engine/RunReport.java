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
 * (topological) and artifacts are sorted by id, so saved runs are deterministic. {@code runId} and
 * {@code auditHeadHash} are null when the run was not audited, or when the audit log failed
 * so the trail is known to be incomplete; otherwise the head hash is the last audit event's
 * hash and can be passed to {@code InMemoryAuditLog.verify(runId, expectedHeadHash)}.
 */
public record RunReport(RunStatus status, Map<String, NodeState> finalStates, Map<String, NodeOutcome> outcomes,
						Map<String, Artifact> artifacts, String runId, String auditHeadHash) {

	public RunReport(RunStatus status, Map<String, NodeState> finalStates, Map<String, NodeOutcome> outcomes,
			Map<String, Artifact> artifacts) {
		this(status, finalStates, outcomes, artifacts, null, null);
	}

	public RunReport {
		Objects.requireNonNull(status, "status must not be null");
		finalStates = finalStates == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(finalStates));
		outcomes = outcomes == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(outcomes));
		artifacts = artifacts == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(artifacts));
	}
}