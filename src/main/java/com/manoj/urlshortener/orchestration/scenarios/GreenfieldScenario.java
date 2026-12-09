package com.manoj.urlshortener.orchestration.scenarios;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agents.FlakyAgent;
import com.manoj.urlshortener.orchestration.agents.StubAgents;
import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.engine.ApprovalConfig;
import com.manoj.urlshortener.orchestration.engine.CoordinatorConfig;
import com.manoj.urlshortener.orchestration.engine.RunReport;
import com.manoj.urlshortener.orchestration.engine.WorkflowCoordinator;
import com.manoj.urlshortener.orchestration.metrics.MetricsCalculator;
import com.manoj.urlshortener.orchestration.metrics.RunMetrics;
import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import com.manoj.urlshortener.orchestration.policy.PolicyEngine;
import com.manoj.urlshortener.orchestration.workspace.Workspace;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Scenario 1, greenfield: build a URL shortener from nothing. A requirement goes through plan, design,
 * code, test, review and deploy. The coder fails once and is retried, and the release is written to a
 * protected path, so a human (here, a script) must approve that single write.
 */
public final class GreenfieldScenario {

	public static final String NAME = "greenfield";

	static final String CONTROLLER = "src/main/java/com/example/ShortUrlController.java";
	static final String SERVICE = "src/main/java/com/example/ShortUrlService.java";
	static final String TEST = "src/test/java/com/example/ShortUrlServiceTest.java";
	static final String RELEASE = "deploy/release.txt";

	private static final String REQUIREMENTS = "Build a URL shortener: create short links, redirect to the original, "
			+ "support expiry and count clicks.";

	private GreenfieldScenario() {
	}

	public static ScenarioResult run() {
		StepClock clock = new StepClock(Instant.parse("2026-01-01T09:00:00Z"), Duration.ofSeconds(1));
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		Workspace workspace = new Workspace(50, 10_000);
		PolicyEngine policy = new PolicyEngine(
				PolicyEngine.standardRules(List.of("src/", "deploy/"), List.of("deploy/"), Set.of()), log);
		ApprovalBoard board = new ApprovalBoard();

		Map<String, String> code = new LinkedHashMap<>();
		code.put(CONTROLLER, "class ShortUrlController {}");
		code.put(SERVICE, "class ShortUrlService {}");
		code.put(TEST, "class ShortUrlServiceTest {}");

		Map<String, Agent> agents = new HashMap<>();
		agents.put("planner", StubAgents.planner());
		agents.put("architect", StubAgents.architect());
		agents.put("coder", new FlakyAgent(StubAgents.coder(code), 1));
		agents.put("tester", StubAgents.tester(List.of(CONTROLLER, SERVICE, TEST)));
		agents.put("reviewer", StubAgents.reviewer());
		agents.put("deployer", StubAgents.deployer(RELEASE));

		WorkflowDefinition definition = new WorkflowDefinition(List.of(node("plan", "planner", 1),
				node("design", "architect", 1, "plan"), node("code", "coder", 3, "design"),
				node("test", "tester", 1, "code"), node("review", "reviewer", 1, "test"),
				node("deploy", "deployer", 1, "review")));

		ExecutorService workers = Executors.newSingleThreadExecutor();
		try (ApprovalAutopilot autopilot = new ApprovalAutopilot(board, ApprovalAutopilot.approveAll())) {
			CoordinatorConfig config = new CoordinatorConfig(agents, Map.of(), Map.of(), workers, d -> {
			}, clock, () -> false, 5, log, workspace, policy,
					new ApprovalConfig(board, Duration.ofSeconds(30), 1));
			RunReport report = new WorkflowCoordinator(definition, config).run(NAME,
					Map.of("requirements", Artifact.of("requirements", 1, "user", REQUIREMENTS)));
			RunMetrics metrics = MetricsCalculator.compute(report, log.events(NAME));
			return new ScenarioResult(NAME, "Scenario 1: greenfield, a URL shortener from scratch",
					"A requirement becomes working code through six agents in dependency order. The coder is "
							+ "made to fail once and is retried inside its node, which recovers without anyone "
							+ "stepping in. The test and review nodes gate the release. The deploy node writes to a protected "
							+ "path, so that one write waits for approval and is applied only after it. Every step, "
							+ "policy decision and approval is in the hash-chained audit trail.",
					report, log.events(NAME), metrics, workspace.files());
		}
		finally {
			workers.shutdownNow();
		}
	}

	private static WorkflowNode node(String id, String agent, int attempts, String... dependsOn) {
		return new WorkflowNode(id, agent, Set.of(dependsOn), false, new RetryPolicy(attempts, Duration.ZERO), null);
	}
}
