package com.manoj.urlshortener.orchestration.metrics;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.engine.AttemptRecord;
import com.manoj.urlshortener.orchestration.engine.CoordinatorConfig;
import com.manoj.urlshortener.orchestration.engine.NodeOutcome;
import com.manoj.urlshortener.orchestration.engine.RunReport;
import com.manoj.urlshortener.orchestration.engine.RunStatus;
import com.manoj.urlshortener.orchestration.engine.WorkflowCoordinator;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsCalculatorTest {

	private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

	/** A clock the test moves by hand, so every audit timestamp is exact. */
	private static final class SettableClock extends Clock {

		private volatile Instant now = T0;

		void at(long seconds) {
			now = T0.plusSeconds(seconds);
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}

	private final SettableClock clock = new SettableClock();
	private final InMemoryAuditLog log = new InMemoryAuditLog(clock);

	private void event(long second, String runId, String node, AuditEventType type, Map<String, String> details) {
		clock.at(second);
		log.record(runId, node, type, "test", details);
	}

	private static Map<String, String> move(String from, String to) {
		return Map.of("from", from, "to", to);
	}

	private static AttemptRecord attempt(int n, String agent, boolean fallback, boolean ok, long start, long end) {
		return new AttemptRecord(n, agent, fallback, ok, ok ? null : "boom", T0.plusSeconds(start),
				T0.plusSeconds(end));
	}

	/**
	 * A succeeds first time; B waits 10 s for approval, fails once, then succeeds on its fallback; C
	 * fails twice and is rolled back; D is skipped.
	 */
	private RunReport buildRun() {
		event(0, "run-1", null, AuditEventType.RUN_STARTED, Map.of("nodes", "4"));
		event(1, "run-1", "A", AuditEventType.NODE_TRANSITION, move("READY", "RUNNING"));
		event(2, "run-1", "B", AuditEventType.NODE_TRANSITION, move("READY", "AWAITING_APPROVAL"));
		event(3, "run-1", "A", AuditEventType.NODE_OUTCOME, Map.of("status", "SUCCEEDED", "attempts", "1"));
		event(5, "run-1", "C", AuditEventType.NODE_TRANSITION, move("READY", "RUNNING"));
		event(6, "run-1", "C", AuditEventType.POLICY_DECISION, Map.of("outcome", "ALLOW"));
		event(7, "run-1", "C", AuditEventType.POLICY_DECISION, Map.of("outcome", "ALLOW"));
		event(8, "run-1", "C", AuditEventType.POLICY_DECISION, Map.of("outcome", "DENY"));
		event(9, "run-1", null, AuditEventType.REPLAN, Map.of("outcome", "APPLIED"));
		event(10, "run-1", null, AuditEventType.REPLAN, Map.of("outcome", "REFUSED"));
		event(12, "run-1", "B", AuditEventType.APPROVAL_DECISION, Map.of("decision", "APPROVE"));
		event(12, "run-1", "B", AuditEventType.NODE_TRANSITION, move("AWAITING_APPROVAL", "RUNNING"));
		event(20, "run-1", "C", AuditEventType.NODE_OUTCOME, Map.of("status", "FAILED", "attempts", "2"));
		event(20, "run-1", "C", AuditEventType.NODE_TRANSITION, move("FAILED", "ROLLED_BACK"));
		event(30, "run-1", "B", AuditEventType.NODE_OUTCOME, Map.of("status", "SUCCEEDED", "attempts", "2"));
		event(60, "run-1", null, AuditEventType.RUN_FINISHED, Map.of("status", "FAILED"));
		// another run in the same log must not leak in
		event(61, "run-2", null, AuditEventType.RUN_STARTED, Map.of("nodes", "1"));
		event(62, "run-2", "X", AuditEventType.POLICY_DECISION, Map.of("outcome", "DENY"));

		Map<String, NodeState> states = new LinkedHashMap<>();
		states.put("A", NodeState.SUCCEEDED);
		states.put("B", NodeState.SUCCEEDED);
		states.put("C", NodeState.ROLLED_BACK);
		states.put("D", NodeState.SKIPPED);
		Map<String, NodeOutcome> outcomes = new LinkedHashMap<>();
		outcomes.put("A", new NodeOutcome("A", NodeOutcome.Status.SUCCEEDED, null,
				List.of(attempt(1, "agent-A", false, true, 1, 3)), null));
		outcomes.put("B", new NodeOutcome("B", NodeOutcome.Status.SUCCEEDED, null, List.of(
				attempt(1, "agent-B", false, false, 12, 20), attempt(2, "agent-B2", true, true, 21, 30)), null));
		outcomes.put("C", new NodeOutcome("C", NodeOutcome.Status.FAILED, null, List.of(
				attempt(1, "agent-C", false, false, 5, 10), attempt(2, "agent-C", false, false, 11, 20)), "boom"));
		return new RunReport(RunStatus.FAILED, states, outcomes, Map.of(), "run-1", log.headHash("run-1"));
	}

	@Test
	void computesEveryNumberFromAHandBuiltRun() {
		RunReport report = buildRun();

		RunMetrics m = MetricsCalculator.compute(report, log.events("run-1"));

		assertThat(m.totalNodes()).isEqualTo(4);
		assertThat(m.nodesByState()).containsEntry(NodeState.SUCCEEDED, 2).containsEntry(NodeState.ROLLED_BACK, 1)
				.containsEntry(NodeState.SKIPPED, 1);
		assertThat(m.successRate()).isEqualTo(0.5);
		assertThat(m.nodesExecuted()).isEqualTo(3);
		assertThat(m.firstAttemptSuccessRate()).isEqualTo(1.0 / 3.0);
		assertThat(m.totalAttempts()).isEqualTo(5);
		assertThat(m.retries()).isEqualTo(2);
		assertThat(m.fallbackAttempts()).isEqualTo(1);
		assertThat(m.rollbacks()).isEqualTo(1);
		assertThat(m.replans()).isEqualTo(1);
		assertThat(m.replansRefused()).isEqualTo(1);
		assertThat(m.policyDecisions()).containsEntry("ALLOW", 2).containsEntry("DENY", 1);
		assertThat(m.approvalDecisions()).containsEntry("APPROVE", 1);
		assertThat(m.totalApprovalWait()).isEqualTo(Duration.ofSeconds(10));
		assertThat(m.longestApprovalWait()).isEqualTo(Duration.ofSeconds(10));
		assertThat(m.recoveredNodes()).isEqualTo(1);
		assertThat(m.meanTimeToRecover()).isEqualTo(Duration.ofSeconds(10));
		assertThat(m.firstFailedNode()).isEqualTo("C");
		assertThat(m.runDuration()).isEqualTo(Duration.ofSeconds(60));
		assertThat(m.auditVerified()).isTrue();
	}

	@Test
	void reportsEachNodeInOrderWithItsDuration() {
		RunMetrics m = MetricsCalculator.compute(buildRun(), log.events("run-1"));

		assertThat(m.nodes()).extracting(NodeMetrics::nodeId).containsExactly("A", "B", "C", "D");
		assertThat(m.nodes().get(0).duration()).isEqualTo(Duration.ofSeconds(2));
		assertThat(m.nodes().get(1).duration()).isEqualTo(Duration.ofSeconds(18));
		assertThat(m.nodes().get(1).usedFallback()).isTrue();
		assertThat(m.nodes().get(1).retries()).isEqualTo(1);
		assertThat(m.nodes().get(2).duration()).isEqualTo(Duration.ofSeconds(15));
		assertThat(m.nodes().get(3).attempts()).isZero();
		assertThat(m.nodes().get(3).duration()).isEqualTo(Duration.ZERO);
	}

	@Test
	void metricsAreNotMarkedVerifiedWithoutAMatchingHeadHash() {
		RunReport report = buildRun();
		RunReport noHash = new RunReport(report.status(), report.finalStates(), report.outcomes(), Map.of(), "run-1",
				null);
		RunReport wrongHash = new RunReport(report.status(), report.finalStates(), report.outcomes(), Map.of(),
				"run-1", "0".repeat(64));

		assertThat(MetricsCalculator.compute(noHash, log.events("run-1")).auditVerified()).isFalse();
		assertThat(MetricsCalculator.compute(wrongHash, log.events("run-1")).auditVerified()).isFalse();
		assertThat(MetricsCalculator.compute(report, List.of()).auditVerified()).isFalse();
		assertThat(MetricsCalculator.compute(report, List.of()).runDuration()).isEqualTo(Duration.ZERO);
	}

	@Test
	void emptyRunGivesZerosNotNaN() {
		RunMetrics m = MetricsCalculator.compute(new RunReport(RunStatus.SUCCEEDED, Map.of(), Map.of(), Map.of()),
				List.of());

		assertThat(m.successRate()).isEqualTo(0.0);
		assertThat(m.firstAttemptSuccessRate()).isEqualTo(0.0);
		assertThat(m.meanTimeToRecover()).isEqualTo(Duration.ZERO);
		assertThat(m.firstFailedNode()).isNull();
		assertThat(m.nodes()).isEmpty();
	}

	@Test
	void realRunWithOneRetryIsCountedCorrectly() {
		Clock fixed = Clock.fixed(T0, ZoneOffset.UTC);
		InMemoryAuditLog realLog = new InMemoryAuditLog(fixed);
		AtomicInteger bCalls = new AtomicInteger();
		Map<String, Agent> agents = Map.of("agent-A", agent("A", () -> {
		}), "agent-B", agent("B", () -> {
			if (bCalls.incrementAndGet() == 1) {
				throw new IllegalStateException("flaky");
			}
		}), "agent-C", agent("C", () -> {
		}));
		WorkflowDefinition definition = new WorkflowDefinition(List.of(
				new WorkflowNode("A", "agent-A", Set.of(), false, new RetryPolicy(1, Duration.ZERO), null),
				new WorkflowNode("B", "agent-B", Set.of("A"), false, new RetryPolicy(2, Duration.ZERO), null),
				new WorkflowNode("C", "agent-C", Set.of("B"), false, new RetryPolicy(1, Duration.ZERO), null)));
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			CoordinatorConfig config = new CoordinatorConfig(agents, Map.of(), Map.of(), pool, d -> {
			}, fixed, () -> false, 5, realLog);
			RunReport report = new WorkflowCoordinator(definition, config).run("run-1", Map.of());

			RunMetrics m = MetricsCalculator.compute(report, realLog.events("run-1"));

			assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
			assertThat(m.successRate()).isEqualTo(1.0);
			assertThat(m.totalAttempts()).isEqualTo(4);
			assertThat(m.retries()).isEqualTo(1);
			assertThat(m.firstAttemptSuccessRate()).isEqualTo(2.0 / 3.0);
			assertThat(m.recoveredNodes()).isEqualTo(1);
			assertThat(m.firstFailedNode()).isNull();
			assertThat(m.auditVerified()).isTrue();
		}
		finally {
			pool.shutdownNow();
		}
	}

	private static Agent agent(String id, Runnable body) {
		return new Agent() {
			@Override
			public AgentResult execute(AgentInput input) {
				body.run();
				return new AgentResult(List.of(), id + " done");
			}

			@Override
			public String name() {
				return "agent-" + id;
			}
		};
	}

	@Test
	void eventsOfOtherRunsAreIgnored() {
		RunReport report = buildRun();
		List<AuditEvent> everything = new java.util.ArrayList<>(log.events("run-1"));
		everything.addAll(log.events("run-2"));

		RunMetrics m = MetricsCalculator.compute(report, everything);

		assertThat(m.policyDecisions()).containsEntry("DENY", 1);
		assertThat(m.auditVerified()).isTrue();
	}
}
