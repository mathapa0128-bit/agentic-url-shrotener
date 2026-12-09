package com.manoj.urlshortener.orchestration.policy;

import java.util.List;

/** Changes to protected files or directories are not denied, but need a human approval. */
public final class ProtectedPathRule implements PolicyRule {

	private final List<String> protectedPatterns;

	public ProtectedPathRule(List<String> protectedPatterns) {
		if (protectedPatterns == null) {
			throw new IllegalArgumentException("protectedPatterns must not be null");
		}
		this.protectedPatterns = List.copyOf(protectedPatterns);
	}

	@Override
	public String name() {
		return "protected-path";
	}

	@Override
	public PolicyDecision evaluate(ChangeRequest request) {
		return request.path() != null && PathPatterns.matchesAny(request.path(), protectedPatterns)
				? PolicyDecision.requireApproval(name(), "path is protected and needs a human approval")
				: PolicyDecision.allow();
	}
}
