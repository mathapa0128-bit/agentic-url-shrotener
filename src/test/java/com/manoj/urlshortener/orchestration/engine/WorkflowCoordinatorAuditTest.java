package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.AuditSink;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.audit.VerificationResult;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowCoordinatorAuditTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
	private static final RetryPolicy ONE_TRY = new RetryPolicy(1, Duration.ZERO);

	private static WorkflowNode node(String id, String... dependsOn) {
		return new WorkflowNode(id, "agent-" + id, Set.of(dependsOn), false, ONE_TRY, null);
	}

	/** A -> (B, C) -> D */
	private static WorkflowDefinition diamond() {
		return new WorkflowDefinition(List.of(node("A"), node("B", "A"), node("C", "A"), node("D", "B", "C")));
	}

	private static Agent agent(String name, boolean fail) {
		return new Agent() {
			@Override
			public AgentResult execute(AgentInput input) {
				if (fail) {
					throw new RuntimeException(name + " broke");
				}
				return new AgentResult(List.of(), name + " done");
			}

			@Override
			public String name() {
				return name;
			}
		};
	}

	private static Map<String, Agent> agents(String failingNode) {
		Map<String, Agent> agents = new java.util.HashMap<>();
		for (String id : List.of("A", "B", "C", "D")) {
			agents.put("agent-" + id, agent("agent-" + id, id.equals(failingNode)));
		}
		return agents;
	}

	private static CoordinatorConfig config(Map<String, Agent> agents, ExecutorService pool, AuditSink sink) {
		return new CoordinatorConfig(agents, Map.of(), Map.of(), pool, duration -> {
		}, CLOCK, () -> false, 3, sink);
	}

	private static List<AuditEvent> ofType(List<AuditEvent> events, AuditEventType type) {
		return events.stream().filter(e -> e.type() == type).toList();
	}

	@Test
	void auditedRunRecordsStartTransitionsOutcomesAndFinishAsOneValidChain() {
		InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			RunReport report = new WorkflowCoordinator(diamond(), config(agents(null), pool, log)).run("run-ok",
					Map.of());

			List<AuditEvent> events = log.events("run-ok");
			assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
			assertThat(report.runId()).isEqualTo("run-ok");
			assertThat(events.get(0).type()).isEqualTo(AuditEventType.RUN_STARTED);
			assertThat(events.get(events.size() - 1).type()).isEqualTo(AuditEventType.RUN_FINISHED);
			assertThat(events.get(events.size() - 1).details()).containsEntry("status", "SUCCEEDED");
			assertThat(ofType(events, AuditEventType.NODE_TRANSITION)).hasSize(12);
			assertThat(ofType(events, AuditEventType.NODE_OUTCOME)).hasSize(4);
			assertThat(InMemoryAuditLog.verify(events).valid()).isTrue();
			assertThat(report.auditHeadHash()).isEqualTo(log.headHash("run-ok"));
			assertThat(log.verify("run-ok", report.auditHeadHash()).valid()).isTrue();
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void failedNodeAndItsCascadeSkipAreRecordedWithTheReason() {
		InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			RunReport report = new WorkflowCoordinator(diamond(), config(agents("B"), pool, log)).run("run-fail",
					Map.of());

			List<AuditEvent> events = log.events("run-fail");
			assertThat(report.status()).isEqualTo(RunStatus.FAILED);
			AuditEvent failedOutcome = ofType(events, AuditEventType.NODE_OUTCOME).stream()
					.filter(e -> "B".equals(e.nodeId())).findFirst().orElseThrow();
			assertThat(failedOutcome.details()).containsEntry("status", "FAILED");
			assertThat(failedOutcome.details().get("reason")).contains("agent-B broke");
			assertThat(ofType(events, AuditEventType.NODE_TRANSITION)).anyMatch(
					e -> "D".equals(e.nodeId()) && "SKIPPED".equals(e.details().get("to")));
			assertThat(events.get(events.size() - 1).details()).containsEntry("status", "FAILED");
			assertThat(log.verify("run-fail", report.auditHeadHash()).valid()).isTrue();
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void savedHeadHashExposesEventsRemovedFromTheEndOfTheTrail() {
		InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			RunReport report = new WorkflowCoordinator(diamond(), config(agents(null), pool, log)).run("run-cut",
					Map.of());
			List<AuditEvent> all = log.events("run-cut");
			List<AuditEvent> cut = new ArrayList<>(all).subList(0, all.size() - 1);

			assertThat(InMemoryAuditLog.verify(cut).valid()).isTrue();
			VerificationResult result = InMemoryAuditLog.verify(cut, report.auditHeadHash());
			assertThat(result.valid()).isFalse();
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void runWithoutASinkHasNoRunIdOrHeadHash() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			RunReport report = new WorkflowCoordinator(diamond(), config(agents(null), pool, null)).run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
			assertThat(report.runId()).isNull();
			assertThat(report.auditHeadHash()).isNull();
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void generatedRunIdIsAcceptedByTheAuditLog() {
		InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			RunReport report = new WorkflowCoordinator(diamond(), config(agents(null), pool, log)).run(Map.of());

			assertThat(report.runId()).isNotBlank();
			assertThat(log.events(report.runId())).isNotEmpty();
			assertThat(report.auditHeadHash()).isEqualTo(log.headHash(report.runId()));
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void invalidRunIdIsRejectedBeforeAnythingRuns() {
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(),
					config(agents(null), pool, new InMemoryAuditLog(CLOCK)));

			assertThatThrownBy(() -> coordinator.run("../escape", Map.of()))
					.isInstanceOf(IllegalArgumentException.class);
			assertThatThrownBy(() -> coordinator.run(null, Map.of())).isInstanceOf(IllegalArgumentException.class);
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	@Timeout(10)
	void sinkThatFailsFromTheStartSafeStopsTheRunWithoutRunningAnyNode() {
		AtomicInteger agentCalls = new AtomicInteger();
		Map<String, Agent> counting = new java.util.HashMap<>();
		for (String id : List.of("A", "B", "C", "D")) {
			counting.put("agent-" + id, new Agent() {
				@Override
				public AgentResult execute(AgentInput input) {
					agentCalls.incrementAndGet();
					return new AgentResult(List.of(), "done");
				}

				@Override
				public String name() {
					return "agent-" + id;
				}
			});
		}
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			RunReport report = new WorkflowCoordinator(diamond(), config(counting, pool, new BrokenSink(0)))
					.run("run-broken", Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.SAFE_STOPPED);
			assertThat(report.finalStates().values()).containsOnly(NodeState.SAFE_STOPPED);
			assertThat(agentCalls).hasValue(0);
			assertThat(report.auditHeadHash()).isNull();
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	@Timeout(10)
	void sinkThatFailsMidRunStillFinishesAndMarksTheTrailIncomplete() {
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			RunReport report = new WorkflowCoordinator(diamond(), config(agents(null), pool, new BrokenSink(5)))
					.run("run-midway", Map.of());

			assertThat(report.finalStates().values())
					.allMatch(s -> s == NodeState.SUCCEEDED || s == NodeState.SAFE_STOPPED);
			assertThat(report.auditHeadHash()).isNull();
		}
		finally {
			pool.shutdownNow();
		}
	}

	@RepeatedTest(50)
	@Timeout(10)
	void parallelBranchesStillProduceOneValidGapFreeChain() {
		InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			RunReport report = new WorkflowCoordinator(diamond(), config(agents(null), pool, log)).run("run-par",
					Map.of());

			List<AuditEvent> events = log.events("run-par");
			assertThat(events).hasSize(18);
			assertThat(log.verify("run-par", report.auditHeadHash()).valid()).isTrue();
		}
		finally {
			pool.shutdownNow();
		}
	}

	/** Records normally for the first {@code okCalls} calls, then throws on every call. */
	private static final class BrokenSink implements AuditSink {

		private final InMemoryAuditLog delegate = new InMemoryAuditLog(CLOCK);
		private final AtomicInteger calls = new AtomicInteger();
		private final int okCalls;

		BrokenSink(int okCalls) {
			this.okCalls = okCalls;
		}

		@Override
		public AuditEvent record(String runId, String nodeId, AuditEventType type, String actor,
				Map<String, String> details) {
			if (calls.incrementAndGet() > okCalls) {
				throw new IllegalStateException("audit store unavailable");
			}
			return delegate.record(runId, nodeId, type, actor, details);
		}

		@Override
		public String headHash(String runId) {
			return delegate.headHash(runId);
		}
	}
}
