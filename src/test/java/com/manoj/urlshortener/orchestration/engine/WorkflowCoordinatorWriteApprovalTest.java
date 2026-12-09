package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;
import com.manoj.urlshortener.orchestration.approval.ApprovalChoice;
import com.manoj.urlshortener.orchestration.approval.ApprovalResponse;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import com.manoj.urlshortener.orchestration.policy.PolicyDecision;
import com.manoj.urlshortener.orchestration.policy.PolicyEngine;
import com.manoj.urlshortener.orchestration.policy.PolicyOutcome;
import com.manoj.urlshortener.orchestration.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** A policy-flagged write inside a running node waits for a human and is applied only if approved. */
@Timeout(20)
class WorkflowCoordinatorWriteApprovalTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
	private static final String PROTECTED = "src/secure/Key.java";

	private final InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
	private final Workspace workspace = new Workspace(50, 10_000);
	private final PolicyEngine engine = new PolicyEngine(
			PolicyEngine.standardRules(List.of("src/"), List.of("src/secure/"), Set.of()), log);
	private final ApprovalBoard board = new ApprovalBoard();
	private final ExecutorService runner = Executors.newSingleThreadExecutor();
	private final ExecutorService workers = Executors.newFixedThreadPool(2);
	private final AtomicReference<PolicyDecision> seen = new AtomicReference<>();

	@AfterEach
	void shutDown() {
		runner.shutdownNow();
		workers.shutdownNow();
	}

	/** Writes one ordinary file and one protected file; fails if the protected write is not allowed. */
	private Agent agent() {
		return new Agent() {
			@Override
			public AgentResult execute(AgentInput input) {
				input.workspace().write("src/App.java", "class App {}");
				PolicyDecision decision = input.workspace().write(PROTECTED, "class Key {}");
				seen.set(decision);
				if (!decision.isAllowed()) {
					throw new IllegalStateException("protected write refused: " + decision.rule());
				}
				return new AgentResult(List.of(), "wrote both files");
			}

			@Override
			public String name() {
				return "agent-A";
			}
		};
	}

	private CompletableFuture<RunReport> start(ApprovalConfig approvals) {
		WorkflowDefinition definition = new WorkflowDefinition(List
				.of(new WorkflowNode("A", "agent-A", Set.of(), false, new RetryPolicy(1, Duration.ZERO), null)));
		CoordinatorConfig config = new CoordinatorConfig(Map.of("agent-A", agent()), Map.of(), Map.of(), workers,
				d -> {
				}, CLOCK, () -> false, 5, log, workspace, engine, approvals);
		return CompletableFuture.supplyAsync(() -> new WorkflowCoordinator(definition, config).run("run-1", Map.of()),
				runner);
	}

	private void awaitPending() {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (board.find("run-1", "A").isEmpty()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("the protected write never asked for approval");
			}
			Thread.yield();
		}
	}

	@Test
	void approvedProtectedWriteIsAppliedAndPublishedWithTheNode() throws Exception {
		CompletableFuture<RunReport> future = start(new ApprovalConfig(board, Duration.ofSeconds(30), 0));

		awaitPending();
		assertThat(workspace.paths()).isEmpty();
		board.decide("run-1", "A", new ApprovalResponse(ApprovalChoice.APPROVE, "alice", "reviewed"));
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(workspace.read(PROTECTED)).contains("class Key {}");
		assertThat(workspace.read("src/App.java")).isPresent();
		assertThat(seen.get().rule()).isEqualTo("approval");
		assertThat(log.events("run-1").stream().filter(e -> e.type() == AuditEventType.APPROVAL_DECISION)).hasSize(1);
		assertThat(log.verify("run-1", report.auditHeadHash()).valid()).isTrue();
	}

	@Test
	void rejectedProtectedWriteFailsTheNodeAndRollsBackEverythingItWrote() throws Exception {
		CompletableFuture<RunReport> future = start(new ApprovalConfig(board, Duration.ofSeconds(30), 0));

		awaitPending();
		board.decide("run-1", "A", new ApprovalResponse(ApprovalChoice.REJECT, "alice", "no"));
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(report.status()).isEqualTo(RunStatus.FAILED);
		assertThat(report.finalStates().get("A")).isEqualTo(NodeState.ROLLED_BACK);
		assertThat(workspace.paths()).isEmpty();
		assertThat(seen.get().outcome()).isEqualTo(PolicyOutcome.DENY);
	}

	@Test
	void withoutApprovalsTheFlaggedWriteIsStillJustRefused() throws Exception {
		RunReport report = start(null).get(10, TimeUnit.SECONDS);

		assertThat(seen.get().outcome()).isEqualTo(PolicyOutcome.REQUIRE_APPROVAL);
		assertThat(report.status()).isEqualTo(RunStatus.FAILED);
		assertThat(workspace.paths()).isEmpty();
		assertThat(board.pending()).isEmpty();
	}

	@Test
	void unansweredProtectedWriteTimesOutAndRollsBack() throws Exception {
		RunReport report = start(new ApprovalConfig(board, Duration.ofMillis(100), 0)).get(10, TimeUnit.SECONDS);

		assertThat(report.status()).isEqualTo(RunStatus.FAILED);
		assertThat(report.finalStates().get("A")).isEqualTo(NodeState.ROLLED_BACK);
		assertThat(seen.get().rule()).isEqualTo("approval-timeout");
		assertThat(workspace.paths()).isEmpty();
	}
}
