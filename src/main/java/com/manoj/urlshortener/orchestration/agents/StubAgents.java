package com.manoj.urlshortener.orchestration.agents;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.policy.AgentWorkspace;
import com.manoj.urlshortener.orchestration.policy.PolicyDecision;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Deterministic stand-in agents for a software delivery pipeline: planner, architect, coder, tester,
 * reviewer and deployer. They do no real engineering. Each derives its output only from its inputs, so
 * a run is repeatable and a changed requirement visibly flows through every later artifact. They
 * exist so the orchestration can be tested and demonstrated without a model; they say nothing about
 * how well a real model would do the work.
 *
 * <p>Agents that write files do it only through the node's policy-checked {@link AgentWorkspace}.
 * A write that is not allowed fails the node with a message naming the path and the rule, never the
 * content.
 */
public final class StubAgents {

	private static final int SUMMARY_CHARS = 80;

	private StubAgents() {
	}

	/** Turns the {@code requirements} artifact into a {@code plan}. */
	public static Agent planner() {
		return agent("planner", input -> {
			Artifact requirements = require(input, "requirements");
			String plan = "Plan for: " + summary(requirements.content()) + "\n"
					+ "1. Define the API\n2. Implement storage\n3. Implement the service\n4. Write tests\n"
					+ "source=" + shortHash(requirements);
			return result(input, "planner read the requirements and listed four tasks", "plan", plan);
		});
	}

	/** Turns the {@code plan} into a {@code design}. */
	public static Agent architect() {
		return agent("architect", input -> {
			Artifact plan = require(input, "plan");
			String design = "Design: controller -> service -> repository\n" + "plan=" + shortHash(plan);
			return result(input, "architect chose a layered design for the plan", "design", design);
		});
	}

	/**
	 * Writes the given files (path to content) to the workspace, each followed by a line naming the
	 * design it came from, and reports them as the {@code code} artifact.
	 */
	public static Agent coder(Map<String, String> files) {
		Map<String, String> toWrite = new LinkedHashMap<>(Objects.requireNonNull(files, "files must not be null"));
		return agent("coder", input -> {
			Artifact design = require(input, "design");
			AgentWorkspace workspace = requireWorkspace(input);
			List<String> written = new ArrayList<>();
			for (Map.Entry<String, String> file : toWrite.entrySet()) {
				String content = file.getValue() + "\n// design=" + shortHash(design) + "\n";
				PolicyDecision decision = workspace.write(file.getKey(), content);
				if (!decision.isAllowed()) {
					throw refused(file.getKey(), decision);
				}
				written.add(file.getKey());
			}
			return result(input, "coder wrote " + written.size() + " file(s)", "code",
					"files=" + String.join(",", written) + "\ndesign=" + shortHash(design));
		});
	}

	/** Checks that every required path exists and is not empty, and reports a {@code test-report}. */
	public static Agent tester(List<String> requiredPaths) {
		List<String> required = List.copyOf(Objects.requireNonNull(requiredPaths, "requiredPaths must not be null"));
		return agent("tester", input -> {
			AgentWorkspace workspace = requireWorkspace(input);
			List<String> missing = new ArrayList<>();
			for (String path : required) {
				Optional<String> content = workspace.read(path);
				if (content.isEmpty() || content.get().isBlank()) {
					missing.add(path);
				}
			}
			if (!missing.isEmpty()) {
				throw new IllegalStateException("tests failed, missing or empty: " + String.join(", ", missing));
			}
			return result(input, "tester found all " + required.size() + " required file(s)", "test-report",
					"PASS: " + required.size() + " file(s) checked");
		});
	}

	/** Approves only a passing {@code test-report}, producing a {@code review}. */
	public static Agent reviewer() {
		return agent("reviewer", input -> {
			Artifact report = require(input, "test-report");
			if (!report.content().startsWith("PASS")) {
				throw new IllegalStateException("review rejected: the test report does not pass");
			}
			return result(input, "reviewer accepted a passing test report", "review",
					"approved: no findings\nreport=" + shortHash(report));
		});
	}

	/** Writes a release note to {@code releasePath} (often a protected path) and reports a {@code release}. */
	public static Agent deployer(String releasePath) {
		Objects.requireNonNull(releasePath, "releasePath must not be null");
		return agent("deployer", input -> {
			Artifact review = require(input, "review");
			AgentWorkspace workspace = requireWorkspace(input);
			PolicyDecision decision = workspace.write(releasePath, "release of " + shortHash(review) + "\n");
			if (!decision.isAllowed()) {
				throw refused(releasePath, decision);
			}
			return result(input, "deployer wrote the release note", "release", "path=" + releasePath);
		});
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

	private static AgentResult result(AgentInput input, String rationale, String artifactId, String content) {
		return new AgentResult(List.of(Artifact.of(artifactId, 1, input.nodeId(), content)), rationale);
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

	private static IllegalStateException refused(String path, PolicyDecision decision) {
		return new IllegalStateException("write to '" + path + "' refused (" + decision.outcome() + ", "
				+ decision.rule() + ")");
	}

	private static String shortHash(Artifact artifact) {
		return artifact.contentHash().substring(0, 8);
	}

	private static String summary(String text) {
		String firstLine = text.strip().lines().findFirst().orElse("");
		return firstLine.length() <= SUMMARY_CHARS ? firstLine : firstLine.substring(0, SUMMARY_CHARS) + "...";
	}
}
