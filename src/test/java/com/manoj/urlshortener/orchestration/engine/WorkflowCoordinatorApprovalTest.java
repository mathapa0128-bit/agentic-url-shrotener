package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;
import com.manoj.urlshortener.orchestration.approval.ApprovalChoice;
import com.manoj.urlshortener.orchestration.approval.ApprovalResponse;
import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(20)
class WorkflowCoordinatorApprovalTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
	private static final RetryPolicy ONE_TRY = new RetryPolicy(1, Duration.ZERO);

	private final InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
	private final ApprovalBoard board = new ApprovalBoard();
	private final ExecutorService runner = Executors.newSingleThreadExecutor();
	private final ExecutorService workers = Executors.newFixedThreadPool(1);

	@AfterEach
	void shutDown() {
		runner.shutdownNow();
		workers.shutdownNow();
	}

	/** A -> (B needs approval, C) -> D */
	private static WorkflowDefinition diamond() {
		return new WorkflowDefinition(List.of(new WorkflowNode("A", "agent-A", Set.of(), false, ONE_TRY, null),
				new WorkflowNode("B", "agent-B", Set.of("A"), true, ONE_TRY, null),
				new WorkflowNode("C", "agent-C", Set.of("A"), false, ONE_TRY, null),
				new WorkflowNode("D", "agent-D", Set.of("B", "C"), false, ONE_TRY, null)));
	}

	private static Agent agent(String id, java.util.function.Consumer<AgentInput> body) {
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

	private static Map<String, Agent> agents(Agent b, Agent c) {
		Map<String, Agent> agents = new HashMap<>();
		agents.put("agent-A", agent("A", i -> {
		}));
		agents.put("agent-B", b);
		agents.put("agent-C", c);
		agents.put("agent-D", agent("D", i -> {
		}));
		return agents;
	}

	private CompletableFuture<RunReport> start(Map<String, Agent> agents, ApprovalConfig approvals,
			java.util.function.BooleanSupplier killSwitch, Map<String, EntryGate> entryGates, int failureThreshold) {
		CoordinatorConfig config = new CoordinatorConfig(agents, entryGates, Map.of(), workers, d -> {
		}, CLOCK, killSwitch, failureThreshold, log, null, null, approvals);
		return CompletableFuture.supplyAsync(() -> new WorkflowCoordinator(diamond(), config).run("run-1", Map.of()),
				runner);
	}

	private CompletableFuture<RunReport> start(Map<String, Agent> agents, ApprovalConfig approvals) {
		return start(agents, approvals, () -> false, Map.of(), 5);
	}

	private void awaitPending(String nodeId) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (board.find("run-1", nodeId).isEmpty()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("node " + nodeId + " never asked for approval");
			}
			Thread.yield();
		}
	}

	private static ApprovalResponse choice(ApprovalChoice choice, String comment) {
		return new ApprovalResponse(choice, "alice", comment);
	}

	private static void await(CountDownLatch latch) {
		try {
			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	private RunReport get(CompletableFuture<RunReport> future) throws Exception {
		return future.get(10, TimeUnit.SECONDS);
	}

	private List<AuditEvent> events(AuditEventType type) {
		return log.events("run-1").stream().filter(e -> e.type() == type).toList();
	}

	@Test
	void approvedNodeRunsAndAWaitingNodeHoldsNoWorkerThread() throws Exception {
		CountDownLatch cDone = new CountDownLatch(1);
		AtomicBoolean bRan = new AtomicBoolean();
		CompletableFuture<RunReport> future = start(
				agents(agent("B", i -> bRan.set(true)), agent("C", i -> cDone.countDown())),
				new ApprovalConfig(board, Duration.ofSeconds(30), 2));

		awaitPending("B");
		await(cDone); // with a single worker thread, C can only run if waiting B holds none
		assertThat(bRan).isFalse();
		assertThat(board.decide("run-1", "B", choice(ApprovalChoice.APPROVE, "looks fine"))).isTrue();
		RunReport report = get(future);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(bRan).isTrue();
		assertThat(events(AuditEventType.APPROVAL_DECISION)).hasSize(1);
		AuditEvent decision = events(AuditEventType.APPROVAL_DECISION).get(0);
		assertThat(decision.actor()).isEqualTo("alice");
		assertThat(decision.nodeId()).isEqualTo("B");
		assertThat(decision.details()).containsEntry("decision", "APPROVE").containsEntry("comment", "looks fine");
		assertThat(log.verify("run-1", report.auditHeadHash()).valid()).isTrue();
	}

	@Test
	void rejectedNodeFailsItsDependentsButDoesNotTripTheCircuitBreaker() throws Exception {
		CountDownLatch cDone = new CountDownLatch(1);
		AtomicBoolean bRan = new AtomicBoolean();
		CompletableFuture<RunReport> future = start(
				agents(agent("B", i -> bRan.set(true)), agent("C", i -> cDone.countDown())),
				new ApprovalConfig(board, Duration.ofSeconds(30), 2), () -> false, Map.of(), 1);

		awaitPending("B");
		await(cDone);
		board.decide("run-1", "B", choice(ApprovalChoice.REJECT, "not this release"));
		RunReport report = get(future);

		assertThat(bRan).isFalse();
		assertThat(report.status()).isEqualTo(RunStatus.FAILED);
		assertThat(report.finalStates().get("B")).isEqualTo(NodeState.FAILED);
		assertThat(report.finalStates().get("C")).isEqualTo(NodeState.SUCCEEDED);
		assertThat(report.finalStates().get("D")).isEqualTo(NodeState.SKIPPED);
		assertThat(report.outcomes().get("B").reason()).contains("rejected by alice").contains("not this release");
	}

	@Test
	void changesRequestedSendsFeedbackToTheNodeAndAsksAgain() throws Exception {
		AtomicReference<String> feedbackSeen = new AtomicReference<>();
		AtomicInteger bRuns = new AtomicInteger();
		CompletableFuture<RunReport> future = start(agents(agent("B", i -> {
			bRuns.incrementAndGet();
			feedbackSeen.set(i.inputs().containsKey("feedback-B") ? i.inputs().get("feedback-B").content() : null);
		}), agent("C", i -> {
		})), new ApprovalConfig(board, Duration.ofSeconds(30), 2));

		awaitPending("B");
		board.decide("run-1", "B", choice(ApprovalChoice.REQUEST_CHANGES, "use https"));
		awaitPendingAgain("B");
		board.decide("run-1", "B", choice(ApprovalChoice.APPROVE, ""));
		RunReport report = get(future);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(bRuns).hasValue(1);
		assertThat(feedbackSeen.get()).isEqualTo("use https");
		assertThat(events(AuditEventType.APPROVAL_DECISION)).hasSize(2);
	}

	@Test
	void tooManyChangeRequestsFailTheNode() throws Exception {
		CompletableFuture<RunReport> future = start(agents(agent("B", i -> {
		}), agent("C", i -> {
		})), new ApprovalConfig(board, Duration.ofSeconds(30), 1));

		awaitPending("B");
		board.decide("run-1", "B", choice(ApprovalChoice.REQUEST_CHANGES, "first"));
		awaitPendingAgain("B");
		board.decide("run-1", "B", choice(ApprovalChoice.REQUEST_CHANGES, "second"));
		RunReport report = get(future);

		assertThat(report.status()).isEqualTo(RunStatus.FAILED);
		assertThat(report.outcomes().get("B").reason()).contains("changes requested 2 times");
	}

	@Test
	void unansweredApprovalTimesOutAndFailsTheNode() throws Exception {
		CompletableFuture<RunReport> future = start(agents(agent("B", i -> {
		}), agent("C", i -> {
		})), new ApprovalConfig(board, Duration.ofMillis(100), 2));

		RunReport report = get(future);

		assertThat(report.status()).isEqualTo(RunStatus.FAILED);
		assertThat(report.finalStates().get("B")).isEqualTo(NodeState.FAILED);
		assertThat(report.outcomes().get("B").reason()).contains("timed out");
		assertThat(events(AuditEventType.APPROVAL_DECISION).get(0).details()).containsEntry("decision", "TIMEOUT");
		assertThat(board.pending()).isEmpty();
		assertThat(board.decide("run-1", "B", choice(ApprovalChoice.APPROVE, ""))).isFalse();
	}

	@Test
	void stopRequestedWhileWaitingSafeStopsTheNodeAndWithdrawsTheRequest() throws Exception {
		AtomicBoolean kill = new AtomicBoolean();
		CompletableFuture<RunReport> future = start(agents(agent("B", i -> {
		}), agent("C", i -> {
		})), new ApprovalConfig(board, Duration.ofSeconds(30), 2), kill::get, Map.of(), 5);

		awaitPending("B");
		kill.set(true);
		RunReport report = get(future);

		assertThat(report.status()).isEqualTo(RunStatus.SAFE_STOPPED);
		assertThat(report.finalStates().get("B")).isEqualTo(NodeState.SAFE_STOPPED);
		assertThat(board.pending()).isEmpty();
	}

	@Test
	void nodeWhoseEntryGateFailsIsSkippedWithoutAskingAHuman() throws Exception {
		CompletableFuture<RunReport> future = start(agents(agent("B", i -> {
		}), agent("C", i -> {
		})), new ApprovalConfig(board, Duration.ofSeconds(30), 2), () -> false,
				Map.of("B", input -> GateResult.fail("precondition missing")), 5);

		RunReport report = get(future);

		assertThat(report.finalStates().get("B")).isEqualTo(NodeState.SKIPPED);
		assertThat(events(AuditEventType.APPROVAL_DECISION)).isEmpty();
	}

	@Test
	void nodeThatRequiresApprovalNeedsAnApprovalConfig() {
		CoordinatorConfig config = new CoordinatorConfig(agents(agent("B", i -> {
		}), agent("C", i -> {
		})), Map.of(), Map.of(), workers, d -> {
		}, CLOCK, () -> false, 5);

		assertThatThrownBy(() -> new WorkflowCoordinator(diamond(), config))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requires approval");
	}

	private void awaitPendingAgain(String nodeId) {
		awaitPending(nodeId);
	}
}
