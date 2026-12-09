package com.manoj.urlshortener.orchestration.agents;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;
import com.manoj.urlshortener.orchestration.approval.ApprovalChoice;
import com.manoj.urlshortener.orchestration.approval.ApprovalResponse;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.engine.ApprovalConfig;
import com.manoj.urlshortener.orchestration.engine.CoordinatorConfig;
import com.manoj.urlshortener.orchestration.engine.RunReport;
import com.manoj.urlshortener.orchestration.engine.RunStatus;
import com.manoj.urlshortener.orchestration.engine.WorkflowCoordinator;
import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import com.manoj.urlshortener.orchestration.policy.PolicyEngine;
import com.manoj.urlshortener.orchestration.workspace.Workspace;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The stub agents run as a real pipeline: plan, design, code, test, review, deploy. */
@Timeout(30)
class StubPipelineTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
	private static final String CODE_FILE = "src/main/UrlController.java";
	private static final String RELEASE = "deploy/release.txt";

	private final InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
	private final Workspace workspace = new Workspace(50, 10_000);
	private final PolicyEngine engine = new PolicyEngine(
			PolicyEngine.standardRules(List.of("src/", "deploy/"), List.of("deploy/"), Set.of()), log);
	private final ApprovalBoard board = new ApprovalBoard();
	private final ExecutorService runner = Executors.newSingleThreadExecutor();
	private final ExecutorService workers = Executors.newFixedThreadPool(2);

	@AfterEach
	void shutDown() {
		runner.shutdownNow();
		workers.shutdownNow();
	}

	private static WorkflowNode node(String id, String agent, String... dependsOn) {
		return new WorkflowNode(id, agent, Set.of(dependsOn), false, new RetryPolicy(2, Duration.ZERO), null);
	}

	private static WorkflowDefinition pipeline() {
		return new WorkflowDefinition(List.of(node("plan", "planner"), node("design", "architect", "plan"),
				node("code", "coder", "design"), node("test", "tester", "code"), node("review", "reviewer", "test"),
				node("deploy", "deployer", "review")));
	}

	private CompletableFuture<RunReport> start(Agent coder) {
		Map<String, Agent> agents = new HashMap<>();
		agents.put("planner", StubAgents.planner());
		agents.put("architect", StubAgents.architect());
		agents.put("coder", coder);
		agents.put("tester", StubAgents.tester(List.of(CODE_FILE)));
		agents.put("reviewer", StubAgents.reviewer());
		agents.put("deployer", StubAgents.deployer(RELEASE));
		CoordinatorConfig config = new CoordinatorConfig(agents, Map.of(), Map.of(), workers, d -> {
		}, CLOCK, () -> false, 5, log, workspace, engine, new ApprovalConfig(board, Duration.ofSeconds(30), 1));
		return CompletableFuture.supplyAsync(() -> new WorkflowCoordinator(pipeline(), config).run("run-1",
				Map.of("requirements", Artifact.of("requirements", 1, "user", "Build a URL shortener"))), runner);
	}

	private void awaitApproval(String node) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (board.find("run-1", node).isEmpty()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("no approval requested for " + node);
			}
			Thread.yield();
		}
	}

	@Test
	void fullPipelineRunsAndTheProtectedReleaseWaitsForAHuman() throws Exception {
		CompletableFuture<RunReport> future = start(StubAgents.coder(Map.of(CODE_FILE, "class UrlController {}")));

		awaitApproval("deploy");
		assertThat(board.find("run-1", "deploy").get().reason()).contains(RELEASE);
		board.decide("run-1", "deploy", new ApprovalResponse(ApprovalChoice.APPROVE, "alice", "ship it"));
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(report.finalStates().values()).containsOnly(NodeState.SUCCEEDED);
		assertThat(workspace.paths()).containsExactly(RELEASE, CODE_FILE);
		assertThat(report.artifacts().keySet()).contains("plan", "design", "code", "test-report", "review", "release");
		assertThat(log.verify("run-1", report.auditHeadHash()).valid()).isTrue();
	}

	@Test
	void flakyCoderIsRetriedAndStillDeliversOnce() throws Exception {
		FlakyAgent flaky = new FlakyAgent(StubAgents.coder(Map.of(CODE_FILE, "class UrlController {}")), 1);
		CompletableFuture<RunReport> future = start(flaky);

		awaitApproval("deploy");
		board.decide("run-1", "deploy", new ApprovalResponse(ApprovalChoice.APPROVE, "alice", ""));
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(flaky.calls()).isEqualTo(2);
		assertThat(report.outcomes().get("code").attempts()).hasSize(2);
	}

	@Test
	void rejectedReleaseFailsDeployRollsItBackAndLeavesTheCodePublished() throws Exception {
		CompletableFuture<RunReport> future = start(StubAgents.coder(Map.of(CODE_FILE, "class UrlController {}")));

		// the deploy node has two attempts, so the agent asks again after the first rejection
		awaitApproval("deploy");
		board.decide("run-1", "deploy", new ApprovalResponse(ApprovalChoice.REJECT, "alice", "not now"));
		awaitApproval("deploy");
		board.decide("run-1", "deploy", new ApprovalResponse(ApprovalChoice.REJECT, "alice", "still not"));
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(report.status()).isEqualTo(RunStatus.FAILED);
		assertThat(report.finalStates().get("deploy")).isEqualTo(NodeState.ROLLED_BACK);
		assertThat(report.finalStates().get("test")).isEqualTo(NodeState.SUCCEEDED);
		assertThat(report.outcomes().get("deploy").attempts()).hasSize(2);
		assertThat(workspace.paths()).containsExactly(CODE_FILE);
	}
}
