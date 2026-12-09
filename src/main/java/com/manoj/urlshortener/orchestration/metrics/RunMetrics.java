package com.manoj.urlshortener.orchestration.metrics;

import com.manoj.urlshortener.orchestration.engine.RunStatus;
import com.manoj.urlshortener.orchestration.model.NodeState;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reliability numbers for one finished run, worked out from its report and its audit events only,
 * so they can be recomputed later and cannot drift from the trail.
 *
 * <ul>
 * <li>{@code successRate}: nodes that succeeded / all nodes (0 for an empty workflow).</li>
 * <li>{@code firstAttemptSuccessRate}: of the nodes that ran, the share whose first attempt
 * succeeded (0 if none ran).</li>
 * <li>{@code retries}: attempts beyond the first, summed over nodes. {@code fallbackAttempts}: attempts
 * made by a fallback agent.</li>
 * <li>{@code rollbacks}: nodes that ended {@code ROLLED_BACK}.</li>
 * <li>{@code replans}: changed inputs the run acted on; {@code replansRefused}: changes it turned down.</li>
 * <li>{@code policyDecisions} / {@code approvalDecisions}: counts keyed by outcome or decision name.</li>
 * <li>{@code totalApprovalWait} / {@code longestApprovalWait}: time nodes spent awaiting a human.</li>
 * <li>{@code recoveredNodes} / {@code meanTimeToRecover}: nodes that failed at least once and later
 * succeeded, and the mean time from their first failed attempt to that success.</li>
 * <li>{@code firstFailedNode}: the first node whose final outcome was a failure, or null.</li>
 * <li>{@code auditVerified}: true only if the report carries a head hash and the events match it.</li>
 * </ul>
 */
public record RunMetrics(
		String runId,
		RunStatus status,
		int totalNodes,
		Map<NodeState, Integer> nodesByState,
		double successRate,
		int nodesExecuted,
		double firstAttemptSuccessRate,
		int totalAttempts,
		int retries,
		int fallbackAttempts,
		int rollbacks,
		int replans,
		int replansRefused,
		Map<String, Integer> policyDecisions,
		Map<String, Integer> approvalDecisions,
		Duration totalApprovalWait,
		Duration longestApprovalWait,
		int recoveredNodes,
		Duration meanTimeToRecover,
		String firstFailedNode,
		Duration runDuration,
		boolean auditVerified,
		List<NodeMetrics> nodes) {

	public RunMetrics {
		nodesByState = nodesByState == null ? Map.of()
				: Collections.unmodifiableMap(new TreeMap<>(nodesByState));
		policyDecisions = policyDecisions == null ? Map.of()
				: Collections.unmodifiableMap(new TreeMap<>(policyDecisions));
		approvalDecisions = approvalDecisions == null ? Map.of()
				: Collections.unmodifiableMap(new TreeMap<>(approvalDecisions));
		nodes = nodes == null ? List.of() : List.copyOf(nodes);
	}
}
