package com.manoj.urlshortener.orchestration.policy;

/** What a policy rule or the engine decided about a proposed change. */
public enum PolicyOutcome {
	ALLOW,
	REQUIRE_APPROVAL,
	DENY
}
