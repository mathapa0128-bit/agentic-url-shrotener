package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.policy.AgentWorkspace;
import com.manoj.urlshortener.orchestration.policy.PolicyEngine;
import com.manoj.urlshortener.orchestration.policy.WriteApprover;
import com.manoj.urlshortener.orchestration.workspace.Workspace;
import com.manoj.urlshortener.orchestration.workspace.WorkspaceChanges;

import java.util.Map;
import java.util.Objects;

/**
 * One node's private, staged view of the shared workspace. Each attempt starts from the latest
 * shared files; the agent writes only to the staged copy; success publishes just the difference,
 * failure simply drops the staged copy. This is how a node is rolled back without disturbing
 * parallel branches, which a whole-workspace restore could not guarantee.
 */
final class NodeWorkspaceSession implements AttemptScope {

	private final Workspace shared;
	private final Workspace staging;
	private final AgentWorkspace agentWorkspace;
	private Map<String, String> baseline;

	NodeWorkspaceSession(Workspace shared, PolicyEngine engine, String runId, String nodeId) {
		this(shared, engine, null, runId, nodeId);
	}

	NodeWorkspaceSession(Workspace shared, PolicyEngine engine, WriteApprover approver, String runId,
			String nodeId) {
		this.shared = Objects.requireNonNull(shared, "shared must not be null");
		this.staging = shared.copy();
		this.baseline = staging.files();
		this.agentWorkspace = new AgentWorkspace(staging, Objects.requireNonNull(engine, "engine must not be null"),
				approver, runId, nodeId);
	}

	AgentWorkspace agentWorkspace() {
		return agentWorkspace;
	}

	@Override
	public synchronized void beginAttempt() {
		baseline = shared.files();
		staging.replaceAll(baseline);
	}

	@Override
	public synchronized void commit() {
		shared.commit(baseline, WorkspaceChanges.diff(baseline, staging.files()));
	}
}
