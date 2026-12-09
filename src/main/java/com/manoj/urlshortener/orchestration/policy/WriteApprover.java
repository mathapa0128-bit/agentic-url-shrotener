package com.manoj.urlshortener.orchestration.policy;

/**
 * Settles a change the policy engine marked REQUIRE_APPROVAL, usually by asking a human. It
 * returns ALLOW (the change may be applied) or DENY. Anything else, or an exception, is treated
 * as a DENY by the caller, so an approver can never let a change through by failing.
 */
@FunctionalInterface
public interface WriteApprover {

	PolicyDecision resolve(String runId, String nodeId, ChangeRequest request, PolicyDecision pending);
}
