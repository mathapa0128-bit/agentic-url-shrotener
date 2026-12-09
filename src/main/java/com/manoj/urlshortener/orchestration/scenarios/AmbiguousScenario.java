package com.manoj.urlshortener.orchestration.scenarios;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.agents.StubAgents;
import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;
import com.manoj.urlshortener.orchestration.approval.ApprovalChoice;
import com.manoj.urlshortener.orchestration.approval.ApprovalResponse;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.engine.ApprovalConfig;
import com.manoj.urlshortener.orchestration.engine.CoordinatorConfig;
import com.manoj.urlshortener.orchestration.engine.ReplanConfig;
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
import com.manoj.urlshortener.orchestration.replan.ArtifactUpdateBoard;
import com.manoj.urlshortener.orchestration.workspace.Workspace;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Scenario 3, ambiguous: the requirement is vague ("make links expire") and gets clarified while the
 * architect is still working. The engine re-plans: the finished plan and the design in progress are
 * redone against the clarified text, and a second, pointless update is refused. Before any code is
 * written a reviewer asks for a change, and the coder receives that comment as part of its input once
 * the reviewer approves. A tester then checks that the code reflects the clarified requirement.
 */
public final class AmbiguousScenario {

	public static final String NAME = "ambiguous";

	static final String SERVICE = "src/main/java/com/example/ShortUrlService.java";
	static final String RELEASE = "deploy/release.txt";
	static final String VAGUE = "Make links expire.";
	static final String CLARIFIED = "Links expire after 30 days by default; a link may set its own expiry.";
	static final String CHANGE_REQUEST = "Make the per-link expiry optional and store it in UTC.";

	private AmbiguousScenario() {
	}

	public static ScenarioResult run() {
		StepClock clock = new StepClock(Instant.parse("2026-01-03T09:00:00Z"), Duration.ofSeconds(1));
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		Workspace workspace = new Workspace(50, 10_000);
		PolicyEngine policy = new PolicyEngine(
				PolicyEngine.standardRules(List.of("src/", "deploy/"), List.of("deploy/"), Set.of()), log);
		ApprovalBoard board = new ApprovalBoard();
		ArtifactUpdateBoard updates = new ArtifactUpdateBoard();

		Map<String, Agent> agents = new HashMap<>();
		agents.put("planner", StubAgents.planner());
		agents.put("architect", clarifyingArchitect(updates, log));
		agents.put("coder", coder());
		agents.put("tester", requirementTester());
		agents.put("reviewer", StubAgents.reviewer());
		agents.put("deployer", StubAgents.deployer(RELEASE));

		WorkflowDefinition definition = new WorkflowDefinition(List.of(node("plan", "planner", false),
				node("design", "architect", false, "plan"), node("code", "coder", true, "design"),
				node("test", "tester", false, "code"), node("review", "reviewer", false, "test"),
				node("deploy", "deployer", false, "review")));

		ExecutorService workers = Executors.newSingleThreadExecutor();
		AtomicBoolean changesRequested = new AtomicBoolean();
		Function<com.manoj.urlshortener.orchestration.approval.PendingApproval, ApprovalResponse> script = pending -> {
			if ("code".equals(pending.nodeId()) && changesRequested.compareAndSet(false, true)) {
				return new ApprovalResponse(ApprovalChoice.REQUEST_CHANGES, ApprovalAutopilot.NAME, CHANGE_REQUEST);
			}
			return new ApprovalResponse(ApprovalChoice.APPROVE, ApprovalAutopilot.NAME, "scripted approval for the demo");
		};
		try (ApprovalAutopilot autopilot = new ApprovalAutopilot(board, script)) {
			CoordinatorConfig config = new CoordinatorConfig(agents, Map.of(), Map.of(), workers, d -> {
			}, clock, () -> false, 5, log, workspace, policy, new ApprovalConfig(board, Duration.ofSeconds(30), 2),
					new ReplanConfig(updates, 3));
			RunReport report = new WorkflowCoordinator(definition, config).run(NAME,
					Map.of("requirements", Artifact.of("requirements", 1, "user", VAGUE)));
			RunMetrics metrics = MetricsCalculator.compute(report, log.events(NAME));
			return new ScenarioResult(NAME, "Scenario 3: ambiguous, a requirement that changes mid-run",
					"The requirement starts as \"make links expire\", which says nothing about how long. While "
							+ "the architect is working, the requirement is clarified. The engine resets the "
							+ "finished plan, discards the design that was in progress and redoes both against "
							+ "the new text. A second update that changes nothing is refused and recorded. The "
							+ "code step needs approval: the reviewer asks for a change, the step is asked about "
							+ "again, and after approval the coder receives the reviewer's comment as input. The "
							+ "tester then checks that the code reflects the clarified requirement. Every "
							+ "step is in the hash-chained audit trail.",
					report, log.events(NAME), metrics, workspace.files());
		}
		finally {
			workers.shutdownNow();
		}
	}

	/**
	 * On its first call, hands the run a clarified requirement (as a stakeholder would) and waits until
	 * the engine has recorded what it did with it, then does its normal work, which the engine will
	 * discard. It then sends a duplicate that must be refused. Later calls just design.
	 */
	private static Agent clarifyingArchitect(ArtifactUpdateBoard updates, InMemoryAuditLog log) {
		Agent delegate = StubAgents.architect();
		AtomicInteger calls = new AtomicInteger();
		return new Agent() {
			@Override
			public AgentResult execute(AgentInput input) {
				if (calls.incrementAndGet() == 1) {
					submitAndAwait(updates, log, Artifact.of("requirements", 2, "user", CLARIFIED), 1);
					submitAndAwait(updates, log, Artifact.of("requirements", 3, "user", CLARIFIED), 2);
				}
				return delegate.execute(input);
			}

			@Override
			public String name() {
				return delegate.name();
			}
		};
	}

	private static void submitAndAwait(ArtifactUpdateBoard updates, InMemoryAuditLog log, Artifact update,
			int expectedReplanEvents) {
		if (!updates.submit(NAME, update)) {
			throw new IllegalStateException("the run did not accept requirements v" + update.version());
		}
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (replanEvents(log) < expectedReplanEvents) {
			if (System.nanoTime() > deadline) {
				throw new IllegalStateException("the engine did not answer requirements v" + update.version());
			}
			Thread.onSpinWait();
		}
	}

	private static long replanEvents(InMemoryAuditLog log) {
		return log.events(NAME).stream().filter(e -> e.type() == AuditEventType.REPLAN).count();
	}

	/** Writes the service from the requirement and design it is given, plus any reviewer comment. */
	private static Agent coder() {
		return agent("coder", input -> {
			Artifact requirements = require(input, "requirements");
			Artifact design = require(input, "design");
			AgentWorkspace workspace = requireWorkspace(input);
			StringBuilder code = new StringBuilder("class ShortUrlService {}\n");
			code.append("// requirement: ").append(requirements.content()).append('\n');
			code.append("// design=").append(design.contentHash(), 0, 8).append('\n');
			Artifact feedback = input.inputs().get("feedback-code");
			if (feedback != null) {
				code.append("// reviewer: ").append(feedback.content()).append('\n');
			}
			write(workspace, SERVICE, code.toString());
			return new AgentResult(List.of(Artifact.of("code", 1, input.nodeId(), "files=" + SERVICE)),
					feedback == null ? "coder wrote the service" : "coder wrote the service using the reviewer's comment");
		});
	}

	/** Passes only if the code mentions the clarified expiry, so a build from the vague text would fail. */
	private static Agent requirementTester() {
		return agent("tester", input -> {
			AgentWorkspace workspace = requireWorkspace(input);
			String service = workspace.read(SERVICE).orElse("");
			if (!service.contains("30 days")) {
				throw new IllegalStateException("tests failed: the code does not reflect the clarified expiry");
			}
			return new AgentResult(List.of(Artifact.of("test-report", 1, input.nodeId(), "PASS: expiry found")),
					"tester found the clarified expiry in the code");
		});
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

	private static Agent agent(String name, Function<AgentInput, AgentResult> body) {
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

	private static WorkflowNode node(String id, String agent, boolean approval, String... dependsOn) {
		return new WorkflowNode(id, agent, Set.of(dependsOn), approval, new RetryPolicy(1, Duration.ZERO), null);
	}
}
