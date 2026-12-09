package com.manoj.urlshortener.orchestration.policy;

import com.manoj.urlshortener.orchestration.workspace.Workspace;

/** Denies any path the workspace itself would reject (traversal, absolute, odd characters). */
public final class SafePathRule implements PolicyRule {

	@Override
	public String name() {
		return "safe-path";
	}

	@Override
	public PolicyDecision evaluate(ChangeRequest request) {
		return Workspace.isValidPath(request.path()) ? PolicyDecision.allow()
				: PolicyDecision.deny(name(), "path is not a safe relative workspace path");
	}
}
