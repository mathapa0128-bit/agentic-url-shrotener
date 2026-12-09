package com.manoj.urlshortener.orchestration.policy;

import com.manoj.urlshortener.orchestration.workspace.Workspace;

import java.util.Objects;

/**
 * The only way agents change a {@link Workspace}: every write or delete is first decided by the
 * {@link PolicyEngine}, and applied only if the decision is ALLOW. A change that needs approval
 * is not applied; the caller gets the decision and can ask a human. A workspace limit that
 * stops an allowed change is reported as a DENY and audited like any other decision.
 */
public final class GuardedWorkspace {

	private final Workspace workspace;
	private final PolicyEngine engine;

	public GuardedWorkspace(Workspace workspace, PolicyEngine engine) {
		this.workspace = Objects.requireNonNull(workspace, "workspace must not be null");
		this.engine = Objects.requireNonNull(engine, "engine must not be null");
	}

	public PolicyDecision write(String runId, String nodeId, String path, String content) {
		ChangeRequest request = ChangeRequest.write(path, content);
		PolicyDecision decision = engine.decide(runId, nodeId, request);
		if (!decision.isAllowed()) {
			return decision;
		}
		try {
			workspace.write(path, content);
			return decision;
		}
		catch (IllegalArgumentException e) {
			return engine.audit(runId, nodeId, request,
					PolicyDecision.deny("workspace-path", "the workspace rejected the path"));
		}
		catch (IllegalStateException e) {
			return engine.audit(runId, nodeId, request,
					PolicyDecision.deny("workspace-limit", "the workspace size limit was reached"));
		}
	}

	public PolicyDecision delete(String runId, String nodeId, String path) {
		ChangeRequest request = ChangeRequest.delete(path);
		PolicyDecision decision = engine.decide(runId, nodeId, request);
		if (!decision.isAllowed()) {
			return decision;
		}
		try {
			workspace.delete(path);
			return decision;
		}
		catch (IllegalArgumentException e) {
			return engine.audit(runId, nodeId, request,
					PolicyDecision.deny("workspace-path", "the workspace rejected the path"));
		}
	}
}
