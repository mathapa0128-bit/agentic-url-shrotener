package com.manoj.urlshortener.orchestration.scenarios;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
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
import com.manoj.urlshortener.orchestration.policy.AgentWorkspace;
import com.manoj.urlshortener.orchestration.policy.PolicyDecision;
import com.manoj.urlshortener.orchestration.policy.PolicyEngine;
import com.manoj.urlshortener.orchestration.workspace.Workspace;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Scenario 2, brownfield: add click counting to an existing service. The workspace starts with code
 * and a test. The first coder rewrites the service carelessly and drops an existing method; the
 * regression check inside its node catches that against the staged copy, so the damaged file is
 * never published. A second, careful coder takes over as the node's fallback and edits the file
 * in place. A documentation branch runs in parallel with code, test and review, and the release
 * waits for both branches.
 */
public final class BrownfieldScenario {

	public static final String NAME = "brownfield";

	static final String SERVICE = "src/main/java/com/example/ShortUrlService.java";
	static final String TEST = "src/test/java/com/example/ShortUrlServiceTest.java";
	static final String DOCS = "docs/CLICKS.md";
	static final String RELEASE = "deploy/release.txt";

	/** What the service looks like before the run. */
	static final String ORIGINAL_SERVICE = "class ShortUrlService {\n"
			+ "\tString shorten(String url) { return \"abc\"; }\n"
			+ "\tString resolve(String code) { return \"https://example.com\"; }\n"
			+ "}\n";

	private static final String ORIGINAL_TEST = "class ShortUrlServiceTest { /* covers shorten and resolve */ }\n";

	private static final String REQUIREMENTS = "Add click counting to the existing shortener without changing "
			+ "how links are created or resolved.";

	private static final String CLICKS_METHOD = "\tint clicks(String code) { return 0; }\n";

	private BrownfieldScenario() {
	}

	public static ScenarioResult run() {
		StepClock clock = new StepClock(Instant.parse("2026-01-02T09:00:00Z"), Duration.ofSeconds(1));
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		Workspace workspace = new Workspace(50, 10_000);
		workspace.replaceAll(Map.of(SERVICE, ORIGINAL_SERVICE, TEST, ORIGINAL_TEST));
		PolicyEngine policy = new PolicyEngine(PolicyEngine.standardRules(List.of("src/", "docs/", "deploy/"),
				List.of("deploy/"), Set.of()), log);
		ApprovalBoard board = new ApprovalBoard();

		Map<String, Agent> agents = new HashMap<>();
		agents.put("planner", StubAgents.planner());
		agents.put("architect", StubAgents.architect());
		agents.put("careless-coder", carelessCoder());
		agents.put("careful-coder", carefulCoder());
		agents.put("doc-writer", docWriter());
		agents.put("tester", StubAgents.tester(List.of(SERVICE, TEST)));
		agents.put("reviewer", StubAgents.reviewer());
		agents.put("deployer", StubAgents.deployer(RELEASE));

		WorkflowDefinition definition = new WorkflowDefinition(List.of(node("plan", "planner", null),
				node("design", "architect", null, "plan"),
				node("code", "careless-coder", "careful-coder", "design"),
				node("docs", "doc-writer", null, "design"),
				node("test", "tester", null, "code"),
				node("review", "reviewer", null, "test"),
				node("deploy", "deployer", null, "review", "docs")));

		ExecutorService workers = Executors.newFixedThreadPool(2);
		try (ApprovalAutopilot autopilot = new ApprovalAutopilot(board, ApprovalAutopilot.approveAll())) {
			CoordinatorConfig config = new CoordinatorConfig(agents, Map.of(), Map.of(), workers, d -> {
			}, clock, () -> false, 5, log, workspace, policy,
					new ApprovalConfig(board, Duration.ofSeconds(30), 1));
			RunReport report = new WorkflowCoordinator(definition, config).run(NAME,
					Map.of("requirements", Artifact.of("requirements", 1, "user", REQUIREMENTS)));
			RunMetrics metrics = MetricsCalculator.compute(report, log.events(NAME));
			return new ScenarioResult(NAME, "Scenario 2: brownfield, add a feature to existing code",
					"The workspace starts with an existing service and test. The first coder rewrites the service "
							+ "and drops the existing resolve method. Its node runs the existing checks against "
							+ "the staged copy, finds the regression and fails, so the damaged file is dropped "
							+ "and never published. With its one attempt used, the node falls back to a careful "
							+ "coder that edits the file in place and keeps both existing methods. A "
							+ "documentation node runs in parallel with code, test and review, and the "
							+ "release, which needs both branches, waits for them and then for approval of "
							+ "its write to a protected path.",
					report, log.events(NAME), metrics, workspace.files());
		}
		finally {
			workers.shutdownNow();
		}
	}

	/** Rewrites the service from scratch, keeps only what it was asked for, then checks for regressions. */
	private static Agent carelessCoder() {
		return agent("careless-coder", input -> {
			Artifact design = require(input, "design");
			AgentWorkspace workspace = requireWorkspace(input);
			String rewritten = "class ShortUrlService {\n"
					+ "\tString shorten(String url) { return \"abc\"; }\n"
					+ CLICKS_METHOD
					+ "}\n";
			write(workspace, SERVICE, rewritten);
			checkNoRegression(workspace);
			return new AgentResult(List.of(Artifact.of("code", 1, input.nodeId(),
					"files=" + SERVICE + "\ndesign=" + design.contentHash().substring(0, 8))), "rewrote the service");
		});
	}

	/** Adds the new method to the file as it is, so everything that was there stays. */
	private static Agent carefulCoder() {
		return agent("careful-coder", input -> {
			Artifact design = require(input, "design");
			AgentWorkspace workspace = requireWorkspace(input);
			String current = workspace.read(SERVICE)
					.orElseThrow(() -> new IllegalStateException("existing file " + SERVICE + " is missing"));
			int end = current.lastIndexOf('}');
			if (end < 0) {
				throw new IllegalStateException("existing file " + SERVICE + " has no closing brace");
			}
			write(workspace, SERVICE, current.substring(0, end) + CLICKS_METHOD + current.substring(end));
			checkNoRegression(workspace);
			return new AgentResult(List.of(Artifact.of("code", 1, input.nodeId(),
					"files=" + SERVICE + "\ndesign=" + design.contentHash().substring(0, 8))),
					"added clicks() to the existing service");
		});
	}

	private static Agent docWriter() {
		return agent("doc-writer", input -> {
			Artifact design = require(input, "design");
			AgentWorkspace workspace = requireWorkspace(input);
			write(workspace, DOCS, "# Click counting\n\nEach resolve is counted; read it with clicks(code).\n"
					+ "design=" + design.contentHash().substring(0, 8) + "\n");
			return new AgentResult(List.of(Artifact.of("docs", 1, input.nodeId(), "path=" + DOCS)),
					"documented the new method");
		});
	}

	/** Stands in for running the project's existing tests against the node's staged files. */
	private static void checkNoRegression(AgentWorkspace workspace) {
		String service = workspace.read(SERVICE).orElse("");
		for (String existing : List.of("String shorten(", "String resolve(")) {
			if (!service.contains(existing)) {
				throw new IllegalStateException("regression: existing method '" + existing.strip() + "' is gone");
			}
		}
	}

	private static void write(AgentWorkspace workspace, String path, String content) {
		PolicyDecision decision = workspace.write(path, content);
		if (!decision.isAllowed()) {
			throw new IllegalStateException("write to '" + path + "' refused (" + decision.outcome() + ", "
					+ decision.rule() + ")");
		}
	}

	private static Artifact require(AgentInput input, String artifactId) {
		Artifact artifact = input.inputs().get(artifactId);
		if (artifact == null) {
			throw new IllegalStateException("missing input artifact '" + artifactId + "'");
		}
		return artifact;
	}

	private static AgentWorkspace requireWorkspace(AgentInput input) {
		if (input.workspace() == null) {
			throw new IllegalStateException("this agent needs a workspace and none was given");
		}
		return input.workspace();
	}

	private static Agent agent(String name, java.util.function.Function<AgentInput, AgentResult> body) {
		return new Agent() {
			@Override
			public AgentResult execute(AgentInput input) {
				return body.apply(input);
			}

			@Override
			public String name() {
				return name;
			}
		};
	}

	private static WorkflowNode node(String id, String agent, String fallback, String... dependsOn) {
		return new WorkflowNode(id, agent, Set.of(dependsOn), false, new RetryPolicy(1, Duration.ZERO), fallback);
	}
}
