package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import com.manoj.urlshortener.orchestration.model.WorkflowRun;
import com.manoj.urlshortener.orchestration.workspace.WorkspaceConflictException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

class NodeExecutorScopeTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

	private final List<String> calls = new ArrayList<>();

	private AttemptScope recordingScope(Supplier<RuntimeException> commitFailure) {
		return new AttemptScope() {
			@Override
			public void beginAttempt() {
				calls.add("begin");
			}

			@Override
			public void commit() {
				calls.add("commit");
				RuntimeException failure = commitFailure == null ? null : commitFailure.get();
				if (failure != null) {
					throw failure;
				}
			}
		};
	}

	private static Agent agent(String name, boolean[] failures) {
		int[] call = { 0 };
		return new Agent() {
			@Override
			public AgentResult execute(AgentInput input) {
				if (failures[Math.min(call[0]++, failures.length - 1)]) {
					throw new RuntimeException(name + " failed");
				}
				return new AgentResult(List.of(), name + " done");
			}

			@Override
			public String name() {
				return name;
			}
		};
	}

	private NodeOutcome run(int maxAttempts, Agent primary, Agent fallback, ExitGate exitGate, AttemptScope scope) {
		WorkflowNode node = new WorkflowNode("n", "primary", Set.of(), false,
				new RetryPolicy(maxAttempts, Duration.ZERO), fallback == null ? null : "fallback");
		WorkflowRun run = new WorkflowRun(new WorkflowDefinition(List.of(node)));
		run.transition("n", NodeState.READY);
		NodeExecutor executor = new NodeExecutor(run, duration -> {
		}, () -> false, CLOCK, scope);
		return executor.execute(node, new AgentInput("n", Map.of()), primary, fallback, input -> GateResult.pass(),
				exitGate);
	}

	@Test
	void successCommitsOnceAfterBeginningTheAttempt() {
		NodeOutcome outcome = run(1, agent("p", new boolean[] { false }), null, result -> GateResult.pass(),
				recordingScope(null));

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SUCCEEDED);
		assertThat(calls).containsExactly("begin", "commit");
	}

	@Test
	void everyRetryBeginsFreshAndOnlyTheSuccessfulAttemptCommits() {
		NodeOutcome outcome = run(3, agent("p", new boolean[] { true, true, false }), null,
				result -> GateResult.pass(), recordingScope(null));

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SUCCEEDED);
		assertThat(calls).containsExactly("begin", "begin", "begin", "commit");
	}

	@Test
	void exitGateFailureNeverCommits() {
		NodeOutcome outcome = run(1, agent("p", new boolean[] { false }), null,
				result -> GateResult.fail("not good enough"), recordingScope(null));

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.FAILED);
		assertThat(calls).containsExactly("begin");
	}

	@Test
	void fallbackAttemptAlsoBeginsFresh() {
		NodeOutcome outcome = run(1, agent("p", new boolean[] { true }), agent("f", new boolean[] { false }),
				result -> GateResult.pass(), recordingScope(null));

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SUCCEEDED);
		assertThat(calls).containsExactly("begin", "begin", "commit");
	}

	@Test
	void everythingFailingNeverCommits() {
		NodeOutcome outcome = run(2, agent("p", new boolean[] { true }), agent("f", new boolean[] { true }),
				result -> GateResult.pass(), recordingScope(null));

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.FAILED);
		assertThat(calls).containsExactly("begin", "begin", "begin");
	}

	@Test
	void conflictOnCommitFailsTheAttemptAndTheRetryTriesAgain() {
		int[] commits = { 0 };
		NodeOutcome outcome = run(2, agent("p", new boolean[] { false }), null, result -> GateResult.pass(),
				recordingScope(() -> commits[0]++ == 0 ? new WorkspaceConflictException("a.txt moved") : null));

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SUCCEEDED);
		assertThat(outcome.attempts().get(0).failureReason()).contains("workspace conflict").contains("a.txt moved");
		assertThat(calls).containsExactly("begin", "commit", "begin", "commit");
	}

	@Test
	void noScopeBehavesAsBefore() {
		NodeOutcome outcome = run(1, agent("p", new boolean[] { false }), null, result -> GateResult.pass(), null);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SUCCEEDED);
		assertThat(calls).isEmpty();
	}
}
