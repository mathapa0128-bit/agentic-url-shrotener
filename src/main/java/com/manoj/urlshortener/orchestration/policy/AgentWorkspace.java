package com.manoj.urlshortener.orchestration.policy;

import com.manoj.urlshortener.orchestration.workspace.Workspace;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * What an agent sees of the workspace while one node runs: reads and policy-checked writes
 * against that node's own staged copy. Nothing written here reaches the shared workspace until
 * the node succeeds, so a failed node leaves no trace. The run and node ids are fixed, so every
 * policy decision this agent triggers is audited under the right node.
 */
public final class AgentWorkspace {

	private final Workspace staging;
	private final GuardedWorkspace guarded;
	private final String runId;
	private final String nodeId;

	public AgentWorkspace(Workspace staging, PolicyEngine engine, String runId, String nodeId) {
		this(staging, engine, null, runId, nodeId);
	}

	/** With an {@code approver}, writes the policy marks REQUIRE_APPROVAL wait for a human decision. */
	public AgentWorkspace(Workspace staging, PolicyEngine engine, WriteApprover approver, String runId,
			String nodeId) {
		this.staging = Objects.requireNonNull(staging, "staging must not be null");
		this.guarded = new GuardedWorkspace(staging, Objects.requireNonNull(engine, "engine must not be null"),
				approver);
		this.runId = runId;
		this.nodeId = nodeId;
	}

	/** Writes only if the policy allows; the returned decision says what happened. */
	public PolicyDecision write(String path, String content) {
		return guarded.write(runId, nodeId, path, content);
	}

	public PolicyDecision delete(String path) {
		return guarded.delete(runId, nodeId, path);
	}

	public Optional<String> read(String path) {
		return staging.read(path);
	}

	public List<String> paths() {
		return staging.paths();
	}
}
