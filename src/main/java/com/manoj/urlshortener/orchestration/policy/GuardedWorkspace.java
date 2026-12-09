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
	private final WriteApprover approver;

	public GuardedWorkspace(Workspace workspace, PolicyEngine engine) {
		this(workspace, engine, null);
	}

	/** With an {@code approver}, a change marked REQUIRE_APPROVAL is applied if the approver allows it. */
	public GuardedWorkspace(Workspace workspace, PolicyEngine engine, WriteApprover approver) {
		this.workspace = Objects.requireNonNull(workspace, "workspace must not be null");
		this.engine = Objects.requireNonNull(engine, "engine must not be null");
		this.approver = approver;
	}

	public PolicyDecision write(String runId, String nodeId, String path, String content) {
		ChangeRequest request = ChangeRequest.write(path, content);
		PolicyDecision decision = decide(runId, nodeId, request);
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

	/** The engine's decision, with REQUIRE_APPROVAL settled by the approver when there is one. */
	private PolicyDecision decide(String runId, String nodeId, ChangeRequest request) {
		PolicyDecision decision = engine.decide(runId, nodeId, request);
		if (decision.outcome() != PolicyOutcome.REQUIRE_APPROVAL || approver == null) {
			return decision;
		}
		try {
			PolicyDecision settled = approver.resolve(runId, nodeId, request, decision);
			return settled == null ? PolicyDecision.deny("approval-unavailable", "no answer from the approver")
					: settled;
		}
		catch (RuntimeException e) {
			return PolicyDecision.deny("approval-unavailable", "the approver failed");
		}
	}

	public PolicyDecision delete(String runId, String nodeId, String path) {
		ChangeRequest request = ChangeRequest.delete(path);
		PolicyDecision decision = decide(runId, nodeId, request);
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
