package com.manoj.urlshortener.orchestration.policy;

/**
 * One guardrail. Returns {@link PolicyDecision#allow()} when it has no objection. A rule
 * must not put the request's content into its reason.
 */
public interface PolicyRule {

	String name();

	PolicyDecision evaluate(ChangeRequest request);
}
