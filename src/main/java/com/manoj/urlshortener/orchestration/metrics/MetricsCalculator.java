package com.manoj.urlshortener.orchestration.metrics;

import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.engine.AttemptRecord;
import com.manoj.urlshortener.orchestration.engine.NodeOutcome;
import com.manoj.urlshortener.orchestration.engine.RunReport;
import com.manoj.urlshortener.orchestration.model.NodeState;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Turns a {@link RunReport} and its audit events into {@link RunMetrics}. Pure and stateless. */
public final class MetricsCalculator {

	private MetricsCalculator() {
	}

	/**
	 * @param events the run's audit events (events of other runs are ignored); may be empty, in which
	 *               case time-based numbers are zero and {@code auditVerified} is false
	 */
	public static RunMetrics compute(RunReport report, List<AuditEvent> events) {
		Objects.requireNonNull(report, "report must not be null");
		Objects.requireNonNull(events, "events must not be null");
		List<AuditEvent> trail = trailFor(report, events);

		Map<NodeState, Integer> byState = new EnumMap<>(NodeState.class);
		report.finalStates().values().forEach(state -> byState.merge(state, 1, Integer::sum));
		int total = report.finalStates().size();
		int succeeded = byState.getOrDefault(NodeState.SUCCEEDED, 0);

		Map<String, Instant> firstRunning = new HashMap<>();
		Map<String, Instant> outcomeAt = new HashMap<>();
		Map<String, Integer> policy = new TreeMap<>();
		Map<String, Integer> approvals = new TreeMap<>();
		Map<String, Instant> waitingSince = new HashMap<>();
		Duration totalWait = Duration.ZERO;
		Duration longestWait = Duration.ZERO;
		String firstFailed = null;
		int replans = 0;
		int replansRefused = 0;
		Instant started = null;
		Instant finished = null;

		for (AuditEvent event : trail) {
			Map<String, String> d = event.details();
			switch (event.type()) {
				case RUN_STARTED -> started = event.timestamp();
				case RUN_FINISHED -> finished = event.timestamp();
				case POLICY_DECISION -> policy.merge(d.getOrDefault("outcome", "UNKNOWN"), 1, Integer::sum);
				case REPLAN -> {
					if ("APPLIED".equals(d.get("outcome"))) {
						replans++;
					}
					else if ("REFUSED".equals(d.get("outcome"))) {
						replansRefused++;
					}
				}
				case APPROVAL_DECISION -> approvals.merge(d.getOrDefault("decision", "UNKNOWN"), 1, Integer::sum);
				case NODE_OUTCOME -> {
					outcomeAt.put(event.nodeId(), event.timestamp());
					if (firstFailed == null && "FAILED".equals(d.get("status"))) {
						firstFailed = event.nodeId();
					}
				}
				case NODE_TRANSITION -> {
					String node = event.nodeId();
					if ("RUNNING".equals(d.get("to"))) {
						firstRunning.putIfAbsent(node, event.timestamp());
					}
					if ("AWAITING_APPROVAL".equals(d.get("to"))) {
						waitingSince.put(node, event.timestamp());
					}
					if ("AWAITING_APPROVAL".equals(d.get("from")) && waitingSince.containsKey(node)) {
						Duration wait = nonNegative(Duration.between(waitingSince.remove(node), event.timestamp()));
						totalWait = totalWait.plus(wait);
						if (wait.compareTo(longestWait) > 0) {
							longestWait = wait;
						}
					}
				}
			}
		}

		int executed = 0;
		int firstAttemptOk = 0;
		int attemptsTotal = 0;
		int retries = 0;
		int fallback = 0;
		int recovered = 0;
		Duration recoveryTotal = Duration.ZERO;
		List<NodeMetrics> nodes = new ArrayList<>();
		for (Map.Entry<String, NodeState> entry : report.finalStates().entrySet()) {
			String nodeId = entry.getKey();
			NodeOutcome outcome = report.outcomes().get(nodeId);
			List<AttemptRecord> attempts = outcome == null ? List.of() : outcome.attempts();
			int nodeRetries = Math.max(0, attempts.size() - 1);
			boolean usedFallback = attempts.stream().anyMatch(AttemptRecord::usedFallback);
			if (!attempts.isEmpty()) {
				executed++;
				if (attempts.get(0).succeeded()) {
					firstAttemptOk++;
				}
			}
			attemptsTotal += attempts.size();
			retries += nodeRetries;
			fallback += (int) attempts.stream().filter(AttemptRecord::usedFallback).count();
			AttemptRecord firstFailure = attempts.stream().filter(a -> !a.succeeded()).findFirst().orElse(null);
			AttemptRecord success = attempts.stream().filter(AttemptRecord::succeeded).findFirst().orElse(null);
			if (firstFailure != null && success != null) {
				recovered++;
				recoveryTotal = recoveryTotal.plus(nonNegative(Duration.between(firstFailure.endedAt(), success.endedAt())));
			}
			Duration duration = Duration.ZERO;
			if (firstRunning.containsKey(nodeId) && outcomeAt.containsKey(nodeId)) {
				duration = nonNegative(Duration.between(firstRunning.get(nodeId), outcomeAt.get(nodeId)));
			}
			nodes.add(new NodeMetrics(nodeId, entry.getValue(), attempts.size(), nodeRetries, usedFallback, duration));
		}

		Duration runDuration = started != null && finished != null
				? nonNegative(Duration.between(started, finished)) : Duration.ZERO;
		boolean verified = report.auditHeadHash() != null && !trail.isEmpty()
				&& InMemoryAuditLog.verify(trail, report.auditHeadHash()).valid();

		return new RunMetrics(report.runId(), report.status(), total, byState,
				total == 0 ? 0.0 : (double) succeeded / total, executed,
				executed == 0 ? 0.0 : (double) firstAttemptOk / executed, attemptsTotal, retries, fallback,
				byState.getOrDefault(NodeState.ROLLED_BACK, 0), replans, replansRefused, policy, approvals, totalWait, longestWait,
				recovered, recovered == 0 ? Duration.ZERO : recoveryTotal.dividedBy(recovered),
				firstFailed, runDuration, verified, nodes);
	}

	private static List<AuditEvent> trailFor(RunReport report, List<AuditEvent> events) {
		List<AuditEvent> trail = new ArrayList<>();
		for (AuditEvent event : events) {
			if (report.runId() == null || report.runId().equals(event.runId())) {
				trail.add(event);
			}
		}
		trail.sort(Comparator.comparingLong(AuditEvent::sequence));
		return trail;
	}

	private static Duration nonNegative(Duration duration) {
		return duration.isNegative() ? Duration.ZERO : duration;
	}
}
