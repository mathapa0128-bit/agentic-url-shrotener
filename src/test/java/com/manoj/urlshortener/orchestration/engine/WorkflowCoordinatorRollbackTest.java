package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import com.manoj.urlshortener.orchestration.policy.PolicyEngine;
import com.manoj.urlshortener.orchestration.policy.PolicyOutcome;
import com.manoj.urlshortener.orchestration.workspace.Workspace;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowCoordinatorRollbackTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

	private final InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
	private final Workspace workspace = new Workspace(50, 10_000);
	private final PolicyEngine engine = new PolicyEngine(
			PolicyEngine.standardRules(List.of("src/"), List.of(), Set.of()), log);

	private static WorkflowNode node(int attempts, String id, String... dependsOn) {
		return new WorkflowNode(id, "agent-" + id, Set.of(dependsOn), false,
				new RetryPolicy(attempts, Duration.ZERO), null);
	}

	/** A -> (B, C) -> D, where B retries up to {@code bAttempts} times. */
	private static WorkflowDefinition diamond(int bAttempts) {
		return new WorkflowDefinition(List.of(node(1, "A"), node(bAttempts, "B", "A"), node(1, "C", "A"),
				node(1, "D", "B", "C")));
	}

	private static Agent agent(String id, Consumer<AgentInput> body) {
		return new Agent() {
			@Override
			public AgentResult execute(AgentInput input) {
				body.accept(input);
				return new AgentResult(List.of(), id + " done");
			}

			@Override
			public String name() {
				return "agent-" + id;
			}
		};
	}

	private static Agent writes(String id, String path) {
		return agent(id, input -> input.workspace().write(path, "content of " + id));
	}

	private RunReport run(WorkflowDefinition definition, Map<String, Agent> agents) {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			CoordinatorConfig config = new CoordinatorConfig(agents, Map.of(), Map.of(), pool, d -> {
			}, CLOCK, () -> false, 5, log, workspace, engine);
			return new WorkflowCoordinator(definition, config).run("run-1", Map.of());
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void successfulNodesPublishTheirFilesAndLaterNodesSeeThem() {
		AtomicReference<Optional<String>> dSaw = new AtomicReference<>();
		Map<String, Agent> agents = new HashMap<>();
		agents.put("agent-A", writes("A", "src/A.java"));
		agents.put("agent-B", writes("B", "src/B.java"));
		agents.put("agent-C", writes("C", "src/C.java"));
		agents.put("agent-D", agent("D", input -> dSaw.set(input.workspace().read("src/B.java"))));

		RunReport report = run(diamond(1), agents);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(workspace.paths()).containsExactly("src/A.java", "src/B.java", "src/C.java");
		assertThat(dSaw.get()).contains("content of B");
	}

	@Test
	void failedNodeLeavesNoTraceAndEndsRolledBackWhileSiblingsKeepTheirWork() {
		Map<String, Agent> agents = new HashMap<>();
		agents.put("agent-A", writes("A", "src/A.java"));
		agents.put("agent-B", agent("B", input -> {
			input.workspace().write("src/B.java", "half done");
			throw new IllegalStateException("B broke");
		}));
		agents.put("agent-C", writes("C", "src/C.java"));
		agents.put("agent-D", writes("D", "src/D.java"));

		RunReport report = run(diamond(1), agents);

		assertThat(report.status()).isEqualTo(RunStatus.FAILED);
		assertThat(report.finalStates().get("B")).isEqualTo(NodeState.ROLLED_BACK);
		assertThat(report.finalStates().get("D")).isEqualTo(NodeState.SKIPPED);
		assertThat(workspace.paths()).containsExactly("src/A.java", "src/C.java");
		assertThat(log.events("run-1")).anyMatch(e -> e.type() == AuditEventType.NODE_TRANSITION
				&& "B".equals(e.nodeId()) && "FAILED".equals(e.details().get("from"))
				&& "ROLLED_BACK".equals(e.details().get("to")));
	}

	@Test
	void aRetryStartsFromACleanStageSoEarlyAttemptsLeaveNothingBehind() {
		AtomicInteger bCalls = new AtomicInteger();
		Map<String, Agent> agents = new HashMap<>();
		agents.put("agent-A", writes("A", "src/A.java"));
		agents.put("agent-B", agent("B", input -> {
			if (bCalls.incrementAndGet() == 1) {
				input.workspace().write("src/partial.java", "first attempt");
				throw new IllegalStateException("first attempt failed");
			}
			input.workspace().write("src/B.java", "second attempt");
		}));
		agents.put("agent-C", writes("C", "src/C.java"));
		agents.put("agent-D", writes("D", "src/D.java"));

		RunReport report = run(diamond(2), agents);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(workspace.paths()).containsExactly("src/A.java", "src/B.java", "src/C.java", "src/D.java");
	}

	@RepeatedTest(20)
	@Timeout(10)
	void twoParallelNodesWritingTheSameFileCannotBothWin() {
		CyclicBarrier bothStaged = new CyclicBarrier(2);
		Map<String, Agent> agents = new HashMap<>();
		agents.put("agent-A", writes("A", "src/A.java"));
		agents.put("agent-B", agent("B", input -> {
			input.workspace().write("src/shared.java", "from B");
			await(bothStaged);
		}));
		agents.put("agent-C", agent("C", input -> {
			input.workspace().write("src/shared.java", "from C");
			await(bothStaged);
		}));
		agents.put("agent-D", writes("D", "src/D.java"));

		RunReport report = run(diamond(1), agents);

		assertThat(report.status()).isEqualTo(RunStatus.FAILED);
		long rolledBack = report.finalStates().values().stream().filter(s -> s == NodeState.ROLLED_BACK).count();
		assertThat(rolledBack).isEqualTo(1);
		String loserReason = report.outcomes().values().stream()
				.filter(o -> o.status() == NodeOutcome.Status.FAILED).findFirst().orElseThrow().reason();
		assertThat(loserReason).contains("workspace conflict");
		assertThat(workspace.read("src/shared.java").orElseThrow()).isIn("from B", "from C");
	}

	@Test
	void aWriteThePolicyDeniesIsNeverStagedAndTheDecisionIsAuditedUnderTheNode() {
		AtomicReference<PolicyOutcome> decision = new AtomicReference<>();
		Map<String, Agent> agents = new HashMap<>();
		agents.put("agent-A", agent("A", input -> decision
				.set(input.workspace().write("src/Leak.java", "key=AKIAABCDEFGHIJKLMNOP").outcome())));
		WorkflowDefinition single = new WorkflowDefinition(List.of(node(1, "A")));

		RunReport report = run(single, agents);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(decision.get()).isEqualTo(PolicyOutcome.DENY);
		assertThat(workspace.paths()).isEmpty();
		List<AuditEvent> policyEvents = log.events("run-1").stream()
				.filter(e -> e.type() == AuditEventType.POLICY_DECISION).toList();
		assertThat(policyEvents).hasSize(1);
		assertThat(policyEvents.get(0).nodeId()).isEqualTo("A");
	}

	@Test
	void workspaceAndPolicyEngineMustBeConfiguredTogether() {
		ExecutorService pool = Executors.newFixedThreadPool(1);
		try {
			assertThatThrownBy(() -> new CoordinatorConfig(Map.of(), Map.of(), Map.of(), pool, d -> {
			}, CLOCK, () -> false, 1, log, workspace, null)).isInstanceOf(IllegalArgumentException.class);
		}
		finally {
			pool.shutdownNow();
		}
	}

	private static void await(CyclicBarrier barrier) {
		try {
			barrier.await(5, TimeUnit.SECONDS);
		}
		catch (Exception e) {
			throw new IllegalStateException("branches did not reach the barrier together", e);
		}
	}
}
