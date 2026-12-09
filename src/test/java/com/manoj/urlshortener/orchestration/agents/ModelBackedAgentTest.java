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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelBackedAgentTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

	private final Workspace staging = new Workspace(50, 10_000);
	private final PolicyEngine engine = new PolicyEngine(
			PolicyEngine.standardRules(List.of("src/"), List.of(), Set.of()), new InMemoryAuditLog(CLOCK));
	private final AgentInput input = new AgentInput("design",
			Map.of("plan", Artifact.of("plan", 1, "planner", "build it")),
			new AgentWorkspace(staging, engine, "run-1", "design"));

	private ModelBackedAgent agent(ModelClient client, String writePath, Agent fallback, int max) {
		return new ModelBackedAgent("model-architect", client, "You are an architect.", "design", writePath, fallback,
				max);
	}

	@Test
	void turnsTheModelAnswerIntoAnArtifactAndPutsTheInputsInThePromptAsData() {
		AtomicReference<String> seenInstructions = new AtomicReference<>();
		AtomicReference<String> seenPrompt = new AtomicReference<>();
		Agent agent = agent((instructions, prompt) -> {
			seenInstructions.set(instructions);
			seenPrompt.set(prompt);
			return "layered design";
		}, null, null, 1000);

		AgentResult result = agent.execute(input);

		assertThat(result.outputs().get(0).id()).isEqualTo("design");
		assertThat(result.outputs().get(0).content()).isEqualTo("layered design");
		assertThat(result.outputs().get(0).producedByNodeId()).isEqualTo("design");
		assertThat(seenInstructions.get()).isEqualTo("You are an architect.");
		assertThat(seenPrompt.get()).contains("DATA").contains("--- artifact plan ---").contains("build it");
	}

	@Test
	void longAnswersAreCutAndBlankAnswersFail() {
		AgentResult cut = agent((i, p) -> "x".repeat(50), null, null, 10).execute(input);
		assertThat(cut.outputs().get(0).content()).hasSize(10);
		assertThat(cut.rationale()).contains("cut from 50");

		assertThatThrownBy(() -> agent((i, p) -> "  ", null, null, 10).execute(input))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("empty");
		assertThatThrownBy(() -> agent((i, p) -> null, null, null, 10).execute(input))
				.isInstanceOf(IllegalStateException.class);
	}

	@Test
	void unavailableModelFallsBackWhenThereIsAFallbackAndFailsOtherwise() {
		ModelClient down = (i, p) -> {
			throw new ModelClient.ModelUnavailableException("no api key configured");
		};
		Agent stub = StubAgents.architect();
		AgentInput withPlan = new AgentInput("design", Map.of("plan", Artifact.of("plan", 1, "planner", "build it")),
				input.workspace());

		AgentResult result = agent(down, null, stub, 1000).execute(withPlan);

		assertThat(result.outputs().get(0).content()).startsWith("Design: controller");
		assertThat(result.rationale()).contains("model unavailable").contains("architect");
		assertThatThrownBy(() -> agent(down, null, null, 1000).execute(input))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("no api key configured");
	}

	@Test
	void anAnswerWrittenToAFileGoesThroughThePolicy() {
		agent((i, p) -> "class A {}", "src/A.java", null, 1000).execute(input);
		assertThat(staging.read("src/A.java")).contains("class A {}");

		Agent outside = agent((i, p) -> "class B {}", "etc/B.java", null, 1000);
		assertThatThrownBy(() -> outside.execute(input)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("etc/B.java").hasMessageContaining("DENY");
		assertThat(staging.read("etc/B.java")).isEmpty();
	}

	@Test
	void aSecretInTheModelAnswerIsNotWritten() {
		String leaked = "key = AKIAABCDEFGHIJKLMNOP";
		Agent agent = agent((i, p) -> leaked, "src/Keys.java", null, 1000);

		assertThatThrownBy(() -> agent.execute(input)).isInstanceOf(IllegalStateException.class)
				.hasMessageNotContaining("AKIA");
		assertThat(staging.read("src/Keys.java")).isEmpty();
	}

	@Test
	void constructorRejectsBadSettings() {
		ModelClient client = (i, p) -> "x";
		assertThatThrownBy(() -> new ModelBackedAgent(" ", client, "i", "out", null, null, 10))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new ModelBackedAgent("n", client, "i", "out", null, null, 0))
				.isInstanceOf(IllegalArgumentException.class);
	}
}
