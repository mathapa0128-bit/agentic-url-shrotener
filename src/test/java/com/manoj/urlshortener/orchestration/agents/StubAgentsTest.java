package com.manoj.urlshortener.orchestration.agents;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.policy.AgentWorkspace;
import com.manoj.urlshortener.orchestration.policy.PolicyEngine;
import com.manoj.urlshortener.orchestration.workspace.Workspace;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StubAgentsTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

	private final Workspace staging = new Workspace(50, 10_000);
	private final PolicyEngine engine = new PolicyEngine(
			PolicyEngine.standardRules(List.of("src/", "deploy/"), List.of("deploy/"), Set.of()),
			new InMemoryAuditLog(CLOCK));
	private final AgentWorkspace workspace = new AgentWorkspace(staging, engine, "run-1", "n");

	private AgentInput input(String nodeId, Artifact... artifacts) {
		Map<String, Artifact> inputs = new HashMap<>();
		for (Artifact artifact : artifacts) {
			inputs.put(artifact.id(), artifact);
		}
		return new AgentInput(nodeId, inputs, workspace);
	}

	private static Artifact artifact(String id, String content) {
		return Artifact.of(id, 1, "someone", content);
	}

	@Test
	void plannerIsDeterministicAndFollowsTheRequirements() {
		Agent planner = StubAgents.planner();
		AgentResult first = planner.execute(input("plan", artifact("requirements", "Build a URL shortener")));
		AgentResult again = planner.execute(input("plan", artifact("requirements", "Build a URL shortener")));
		AgentResult changed = planner.execute(input("plan", artifact("requirements", "Build a pastebin")));

		assertThat(first.outputs().get(0).content()).isEqualTo(again.outputs().get(0).content());
		assertThat(first.outputs().get(0).content()).isNotEqualTo(changed.outputs().get(0).content());
		assertThat(first.outputs().get(0).id()).isEqualTo("plan");
		assertThat(first.outputs().get(0).producedByNodeId()).isEqualTo("plan");
		assertThat(first.outputs().get(0).content()).contains("Build a URL shortener");
	}

	@Test
	void anAgentFailsClearlyWhenItsInputIsMissing() {
		assertThatThrownBy(() -> StubAgents.architect().execute(input("design")))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("'plan'");
	}

	@Test
	void coderWritesThroughTheWorkspaceAndReportsTheFiles() {
		Agent coder = StubAgents.coder(Map.of("src/App.java", "class App {}"));

		AgentResult result = coder.execute(input("code", artifact("design", "layered")));

		assertThat(staging.read("src/App.java").get()).startsWith("class App {}").contains("// design=");
		assertThat(result.outputs().get(0).content()).contains("files=src/App.java");
	}

	@Test
	void coderFailsWhenPolicyRefusesAWriteAndNamesPathAndRuleNotContent() {
		Agent coder = StubAgents.coder(Map.of("etc/passwd", "top secret body"));

		assertThatThrownBy(() -> coder.execute(input("code", artifact("design", "layered"))))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("etc/passwd")
				.hasMessageContaining("DENY").hasMessageNotContaining("top secret body");
		assertThat(staging.paths()).isEmpty();
	}

	@Test
	void testerPassesWhenEveryRequiredFileExistsAndFailsListingWhatIsMissing() {
		staging.write("src/App.java", "class App {}");
		Agent tester = StubAgents.tester(List.of("src/App.java"));
		assertThat(tester.execute(input("test")).outputs().get(0).content()).startsWith("PASS");

		Agent strict = StubAgents.tester(List.of("src/App.java", "src/Missing.java"));
		assertThatThrownBy(() -> strict.execute(input("test"))).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("src/Missing.java").hasMessageNotContaining("src/App.java");
	}

	@Test
	void reviewerApprovesOnlyAPassingReport() {
		AgentResult ok = StubAgents.reviewer().execute(input("review", artifact("test-report", "PASS: 2 file(s)")));
		assertThat(ok.outputs().get(0).content()).startsWith("approved");

		assertThatThrownBy(() -> StubAgents.reviewer().execute(input("review", artifact("test-report", "FAIL"))))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("rejected");
	}

	@Test
	void deployerOnAProtectedPathIsRefusedUntilSomeoneApproves() {
		Agent deployer = StubAgents.deployer("deploy/release.txt");

		assertThatThrownBy(() -> deployer.execute(input("deploy", artifact("review", "approved"))))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("REQUIRE_APPROVAL");
		assertThat(staging.paths()).isEmpty();
	}

	@Test
	void agentsThatNeedAWorkspaceFailWithoutOne() {
		AgentInput noWorkspace = new AgentInput("code", Map.of("design", artifact("design", "x")));

		assertThatThrownBy(() -> StubAgents.coder(Map.of("src/A.java", "x")).execute(noWorkspace))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("workspace");
	}

	@Test
	void flakyAgentFailsTheFirstCallsThenWorks() {
		FlakyAgent flaky = new FlakyAgent(StubAgents.planner(), 2);
		AgentInput in = input("plan", artifact("requirements", "x"));

		assertThatThrownBy(() -> flaky.execute(in)).hasMessageContaining("injected failure 1 of 2");
		assertThatThrownBy(() -> flaky.execute(in)).hasMessageContaining("injected failure 2 of 2");
		assertThat(flaky.execute(in).outputs()).hasSize(1);
		assertThat(flaky.calls()).isEqualTo(3);
		assertThat(flaky.name()).isEqualTo("planner");
	}
}
