package com.manoj.urlshortener.orchestration.policy;

import java.util.List;

/** Denies changes outside an allowed set of directories (pattern ends with /) and files. */
public final class AllowedPathRule implements PolicyRule {

	private final List<String> allowed;

	public AllowedPathRule(List<String> allowed) {
		if (allowed == null || allowed.isEmpty()) {
			throw new IllegalArgumentException("allowed must not be empty");
		}
		this.allowed = List.copyOf(allowed);
	}

	@Override
	public String name() {
		return "allowed-path";
	}

	@Override
	public PolicyDecision evaluate(ChangeRequest request) {
		return request.path() != null && PathPatterns.matchesAny(request.path(), allowed) ? PolicyDecision.allow()
				: PolicyDecision.deny(name(), "path is outside the locations agents may change");
	}
}
