package com.manoj.urlshortener.orchestration.policy;

import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.AuditSink;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Runs every rule against a proposed change and combines the answers: any DENY wins, then any
 * REQUIRE_APPROVAL, otherwise ALLOW. It fails closed in two ways: a rule that throws counts
 * as a DENY, and a decision that cannot be written to the audit log becomes a DENY, so no
 * policy decision exists without an audit event.
 */
public final class PolicyEngine {

	private static final String ACTOR = "policy-engine";

	private final List<PolicyRule> rules;
	private final AuditSink auditSink;

	public PolicyEngine(List<PolicyRule> rules, AuditSink auditSink) {
		Objects.requireNonNull(rules, "rules must not be null");
		this.rules = List.copyOf(rules);
		this.auditSink = Objects.requireNonNull(auditSink, "auditSink must not be null");
	}

	/** The standard rule set, in the order they are checked. */
	public static List<PolicyRule> standardRules(List<String> allowedPaths, List<String> protectedPaths,
			java.util.Set<String> allowedDependencies) {
		return List.of(new SafePathRule(), new AllowedPathRule(allowedPaths), new NoSecretsRule(),
				new DependencyAllowlistRule(allowedDependencies), new ProtectedPathRule(protectedPaths));
	}

	/** Evaluates {@code request} and records the decision under {@code runId}. */
	public PolicyDecision decide(String runId, String nodeId, ChangeRequest request) {
		Objects.requireNonNull(request, "request must not be null");
		PolicyDecision decision = evaluate(request);
		return audit(runId, nodeId, request, decision);
	}

	/** Records {@code decision} for {@code request}; if that fails, the result is a DENY. */
	PolicyDecision audit(String runId, String nodeId, ChangeRequest request, PolicyDecision decision) {
		Map<String, String> details = new LinkedHashMap<>();
		details.put("kind", request.kind().name());
		details.put("path", String.valueOf(request.path()));
		details.put("outcome", decision.outcome().name());
		details.put("rule", decision.rule());
		details.put("reason", decision.reason());
		try {
			auditSink.record(runId, nodeId, AuditEventType.POLICY_DECISION, ACTOR, details);
			return decision;
		}
		catch (RuntimeException e) {
			return PolicyDecision.deny("audit-unavailable", "the decision could not be written to the audit log");
		}
	}

	private PolicyDecision evaluate(ChangeRequest request) {
		List<PolicyDecision> objections = new ArrayList<>();
		for (PolicyRule rule : rules) {
			PolicyDecision decision;
			try {
				decision = rule.evaluate(request);
			}
			catch (RuntimeException e) {
				decision = PolicyDecision.deny(rule.name(), "the rule failed while checking this change");
			}
			if (decision.outcome() != PolicyOutcome.ALLOW) {
				objections.add(decision);
			}
		}
		for (PolicyDecision objection : objections) {
			if (objection.outcome() == PolicyOutcome.DENY) {
				return objection;
			}
		}
		return objections.isEmpty() ? PolicyDecision.allow() : objections.get(0);
	}
}
