package com.manoj.urlshortener.orchestration.policy;

/**
 * The result of evaluating a rule (or all rules). {@code rule} names who decided and
 * {@code reason} says why; neither may contain the content that triggered a rule, so a
 * decision is always safe to write to the audit log.
 */
public record PolicyDecision(PolicyOutcome outcome, String rule, String reason) {

	public PolicyDecision {
		if (outcome == null) {
			throw new IllegalArgumentException("outcome must not be null");
		}
		if (rule == null || rule.isBlank()) {
			throw new IllegalArgumentException("rule must not be blank");
		}
		if (reason == null || reason.isBlank()) {
			throw new IllegalArgumentException("reason must not be blank");
		}
	}

	public static PolicyDecision allow() {
		return new PolicyDecision(PolicyOutcome.ALLOW, "policy", "no rule objected");
	}

	public static PolicyDecision deny(String rule, String reason) {
		return new PolicyDecision(PolicyOutcome.DENY, rule, reason);
	}

	public static PolicyDecision requireApproval(String rule, String reason) {
		return new PolicyDecision(PolicyOutcome.REQUIRE_APPROVAL, rule, reason);
	}

	public boolean isAllowed() {
		return outcome == PolicyOutcome.ALLOW;
	}
}
