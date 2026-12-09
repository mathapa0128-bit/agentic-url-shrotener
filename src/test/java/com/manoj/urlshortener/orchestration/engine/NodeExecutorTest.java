package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import com.manoj.urlshortener.orchestration.model.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NodeExecutorTest {

	private static final String NODE_ID = "N";
	private static final AgentInput INPUT = new AgentInput(NODE_ID, Map.of());
	private static final EntryGate ALWAYS_PASS_ENTRY = input -> GateResult.pass();
	private static final ExitGate ALWAYS_PASS_EXIT = result -> GateResult.pass();

	@AfterEach
	void clearInterruptFlag() {
		Thread.interrupted();
	}

	/** A single-node workflow, already moved from PENDING to READY. */
	private record Fixture(WorkflowRun run, WorkflowNode node) {
	}

	private static Fixture readyFixture(RetryPolicy retryPolicy, String fallbackAgentName) {
		WorkflowNode node = new WorkflowNode(NODE_ID, "primary", Set.of(), false, retryPolicy, fallbackAgentName);
		WorkflowDefinition definition = new WorkflowDefinition(List.of(node));
		WorkflowRun run = new WorkflowRun(definition);
		run.transition(NODE_ID, NodeState.READY);
		return new Fixture(run, node);
	}

	private static AgentResult result(String rationale) {
		return new AgentResult(List.of(), rationale);
	}

	private static Clock fixedClock() {
		return Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneId.of("UTC"));
	}

	@Test
	void succeedsOnFirstAttemptWithoutSleeping() {
		Fixture fixture = readyFixture(new RetryPolicy(3, Duration.ofMillis(10)), null);
		ScriptedAgent primary = new ScriptedAgent("primary", () -> fixture.run().state(NODE_ID));
		primary.willReturn(result("done"));
		RecordingSleeper sleeper = new RecordingSleeper(() -> fixture.run().state(NODE_ID));
		NodeExecutor executor = new NodeExecutor(fixture.run(), sleeper, () -> false, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, null, ALWAYS_PASS_ENTRY,
				ALWAYS_PASS_EXIT);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SUCCEEDED);
		assertThat(outcome.attempts()).hasSize(1);
		assertThat(primary.statesAtCall()).containsExactly(NodeState.RUNNING);
		assertThat(sleeper.durations()).isEmpty();
		assertThat(fixture.run().state(NODE_ID)).isEqualTo(NodeState.SUCCEEDED);
	}

	@Test
	void failsTwiceThenSucceedsWithMaxAttemptsThree() {
		Duration backoff = Duration.ofMillis(25);
		Fixture fixture = readyFixture(new RetryPolicy(3, backoff), null);
		ScriptedAgent primary = new ScriptedAgent("primary", () -> fixture.run().state(NODE_ID));
		primary.willThrow(new RuntimeException("boom-1"));
		primary.willThrow(new RuntimeException("boom-2"));
		primary.willReturn(result("done"));
		RecordingSleeper sleeper = new RecordingSleeper(() -> fixture.run().state(NODE_ID));
		NodeExecutor executor = new NodeExecutor(fixture.run(), sleeper, () -> false, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, null, ALWAYS_PASS_ENTRY,
				ALWAYS_PASS_EXIT);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SUCCEEDED);
		assertThat(outcome.attempts()).hasSize(3);
		assertThat(primary.statesAtCall()).containsExactly(NodeState.RUNNING, NodeState.RUNNING, NodeState.RUNNING);
		assertThat(sleeper.durations()).containsExactly(backoff, backoff);
		assertThat(sleeper.statesAtSleep()).containsExactly(NodeState.RETRYING, NodeState.RETRYING);
	}

	@Test
	void retriesExhaustedWithNoFallbackFails() {
		Duration backoff = Duration.ofMillis(5);
		Fixture fixture = readyFixture(new RetryPolicy(3, backoff), null);
		ScriptedAgent primary = new ScriptedAgent("primary", () -> fixture.run().state(NODE_ID));
		primary.willThrow(new RuntimeException("fail-1"));
		primary.willThrow(new RuntimeException("fail-2"));
		primary.willThrow(new RuntimeException("fail-3"));
		RecordingSleeper sleeper = new RecordingSleeper(() -> fixture.run().state(NODE_ID));
		NodeExecutor executor = new NodeExecutor(fixture.run(), sleeper, () -> false, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, null, ALWAYS_PASS_ENTRY,
				ALWAYS_PASS_EXIT);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.FAILED);
		assertThat(outcome.attempts()).hasSize(3);
		assertThat(sleeper.durations()).hasSize(2);
		assertThat(outcome.reason()).isEqualTo("fail-3");
		assertThat(fixture.run().state(NODE_ID)).isEqualTo(NodeState.FAILED);
	}

	@Test
	void exhaustedThenFallbackSucceeds() {
		Duration backoff = Duration.ofMillis(5);
		Fixture fixture = readyFixture(new RetryPolicy(2, backoff), "fallback-agent");
		ScriptedAgent primary = new ScriptedAgent("primary", () -> fixture.run().state(NODE_ID));
		primary.willThrow(new RuntimeException("fail-1"));
		primary.willThrow(new RuntimeException("fail-2"));
		ScriptedAgent fallback = new ScriptedAgent("fallback-agent", () -> fixture.run().state(NODE_ID));
		fallback.willReturn(result("fallback-done"));
		RecordingSleeper sleeper = new RecordingSleeper(() -> fixture.run().state(NODE_ID));
		NodeExecutor executor = new NodeExecutor(fixture.run(), sleeper, () -> false, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, fallback, ALWAYS_PASS_ENTRY,
				ALWAYS_PASS_EXIT);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SUCCEEDED);
		assertThat(outcome.attempts()).hasSize(3);
		AttemptRecord lastAttempt = outcome.attempts().get(2);
		assertThat(lastAttempt.usedFallback()).isTrue();
		assertThat(lastAttempt.agentName()).isEqualTo("fallback-agent");
		assertThat(lastAttempt.succeeded()).isTrue();
		assertThat(sleeper.durations()).hasSize(1);
		assertThat(fixture.run().state(NODE_ID)).isEqualTo(NodeState.SUCCEEDED);
	}

	@Test
	void fallbackAlsoFails() {
		Duration backoff = Duration.ofMillis(5);
		Fixture fixture = readyFixture(new RetryPolicy(1, backoff), "fallback-agent");
		ScriptedAgent primary = new ScriptedAgent("primary", () -> fixture.run().state(NODE_ID));
		primary.willThrow(new RuntimeException("primary-failed"));
		ScriptedAgent fallback = new ScriptedAgent("fallback-agent", () -> fixture.run().state(NODE_ID));
		fallback.willThrow(new RuntimeException("fallback-failed"));
		RecordingSleeper sleeper = new RecordingSleeper(() -> fixture.run().state(NODE_ID));
		NodeExecutor executor = new NodeExecutor(fixture.run(), sleeper, () -> false, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, fallback, ALWAYS_PASS_ENTRY,
				ALWAYS_PASS_EXIT);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.FAILED);
		assertThat(outcome.attempts()).hasSize(2);
		AttemptRecord lastAttempt = outcome.attempts().get(1);
		assertThat(lastAttempt.usedFallback()).isTrue();
		assertThat(lastAttempt.succeeded()).isFalse();
		assertThat(lastAttempt.failureReason()).isEqualTo("fallback-failed");
		assertThat(outcome.reason()).isEqualTo("fallback-failed");
		assertThat(fixture.run().state(NODE_ID)).isEqualTo(NodeState.FAILED);
	}

	@Test
	void agentExceptionIsCountedAsFailedAttempt() {
		Fixture fixture = readyFixture(new RetryPolicy(1, Duration.ofMillis(5)), null);
		ScriptedAgent primary = new ScriptedAgent("primary", () -> fixture.run().state(NODE_ID));
		primary.willThrow(new IllegalArgumentException("bad input"));
		NodeExecutor executor = new NodeExecutor(fixture.run(), new RecordingSleeper(() -> fixture.run().state(NODE_ID)),
				() -> false, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, null, ALWAYS_PASS_ENTRY,
				ALWAYS_PASS_EXIT);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.FAILED);
		AttemptRecord attempt = outcome.attempts().get(0);
		assertThat(attempt.succeeded()).isFalse();
		assertThat(attempt.failureReason()).isEqualTo("bad input");
	}

	@Test
	void exitGateFailureTriggersRetry() {
		Duration backoff = Duration.ofMillis(5);
		Fixture fixture = readyFixture(new RetryPolicy(2, backoff), null);
		ScriptedAgent primary = new ScriptedAgent("primary", () -> fixture.run().state(NODE_ID));
		primary.willReturn(result("attempt-1"));
		primary.willReturn(result("attempt-2"));
		Deque<GateResult> exitResults = new ArrayDeque<>(
				List.of(GateResult.fail("output invalid"), GateResult.pass()));
		ExitGate exitGate = agentResult -> exitResults.poll();
		RecordingSleeper sleeper = new RecordingSleeper(() -> fixture.run().state(NODE_ID));
		NodeExecutor executor = new NodeExecutor(fixture.run(), sleeper, () -> false, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, null, ALWAYS_PASS_ENTRY, exitGate);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SUCCEEDED);
		assertThat(outcome.attempts()).hasSize(2);
		assertThat(outcome.attempts().get(0).succeeded()).isFalse();
		assertThat(outcome.attempts().get(0).failureReason()).isEqualTo("output invalid");
		assertThat(outcome.attempts().get(1).succeeded()).isTrue();
		assertThat(sleeper.durations()).hasSize(1);
	}

	@Test
	void entryGateFailureSkipsNodeWithoutCallingAgent() {
		Fixture fixture = readyFixture(new RetryPolicy(1, Duration.ofMillis(5)), null);
		ScriptedAgent primary = new ScriptedAgent("primary", () -> fixture.run().state(NODE_ID));
		EntryGate failingEntry = input -> GateResult.fail("approval required");
		NodeExecutor executor = new NodeExecutor(fixture.run(), new RecordingSleeper(() -> fixture.run().state(NODE_ID)),
				() -> false, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, null, failingEntry, ALWAYS_PASS_EXIT);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SKIPPED);
		assertThat(outcome.reason()).isEqualTo("approval required");
		assertThat(outcome.attempts()).isEmpty();
		assertThat(primary.callCount()).isZero();
		assertThat(fixture.run().state(NODE_ID)).isEqualTo(NodeState.SKIPPED);
	}

	@Test
	void stopRequestedBeforeStartGivesSafeStoppedWithoutCallingAgent() {
		Fixture fixture = readyFixture(new RetryPolicy(1, Duration.ofMillis(5)), null);
		ScriptedAgent primary = new ScriptedAgent("primary", () -> fixture.run().state(NODE_ID));
		NodeExecutor executor = new NodeExecutor(fixture.run(), new RecordingSleeper(() -> fixture.run().state(NODE_ID)),
				() -> true, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, null, ALWAYS_PASS_ENTRY,
				ALWAYS_PASS_EXIT);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SAFE_STOPPED);
		assertThat(outcome.attempts()).isEmpty();
		assertThat(primary.callCount()).isZero();
		assertThat(fixture.run().state(NODE_ID)).isEqualTo(NodeState.SAFE_STOPPED);
	}

	@Test
	void stopRequestedAfterFirstFailedAttemptStopsBeforeSecondAttempt() {
		Fixture fixture = readyFixture(new RetryPolicy(3, Duration.ofMillis(5)), null);
		AtomicBoolean stopRequested = new AtomicBoolean(false);
		Agent primary = new Agent() {
			@Override
			public AgentResult execute(AgentInput input) {
				stopRequested.set(true);
				throw new RuntimeException("boom");
			}

			@Override
			public String name() {
				return "primary";
			}
		};
		RecordingSleeper sleeper = new RecordingSleeper(() -> fixture.run().state(NODE_ID));
		NodeExecutor executor = new NodeExecutor(fixture.run(), sleeper, stopRequested::get, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, null, ALWAYS_PASS_ENTRY,
				ALWAYS_PASS_EXIT);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.SAFE_STOPPED);
		assertThat(outcome.attempts()).hasSize(1);
		assertThat(sleeper.durations()).hasSize(1);
		assertThat(fixture.run().state(NODE_ID)).isEqualTo(NodeState.SAFE_STOPPED);
	}

	@Test
	void interruptedSleeperFailsNodeAndSetsInterruptFlag() {
		Fixture fixture = readyFixture(new RetryPolicy(2, Duration.ofMillis(5)), null);
		ScriptedAgent primary = new ScriptedAgent("primary", () -> fixture.run().state(NODE_ID));
		primary.willThrow(new RuntimeException("boom"));
		RecordingSleeper sleeper = new RecordingSleeper(() -> fixture.run().state(NODE_ID));
		sleeper.throwInterruptedOnNextSleep();
		NodeExecutor executor = new NodeExecutor(fixture.run(), sleeper, () -> false, fixedClock());

		NodeOutcome outcome = executor.execute(fixture.node(), INPUT, primary, null, ALWAYS_PASS_ENTRY,
				ALWAYS_PASS_EXIT);

		assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.FAILED);
		assertThat(outcome.reason()).isEqualTo("interrupted");
		assertThat(Thread.currentThread().isInterrupted()).isTrue();
		assertThat(fixture.run().state(NODE_ID)).isEqualTo(NodeState.FAILED);
	}

	@Test
	void executingNonReadyNodeThrowsIllegalStateException() {
		WorkflowNode node = new WorkflowNode(NODE_ID, "primary", Set.of(), false,
				new RetryPolicy(1, Duration.ofMillis(5)), null);
		WorkflowDefinition definition = new WorkflowDefinition(List.of(node));
		WorkflowRun run = new WorkflowRun(definition); // left PENDING, never transitioned to READY
		NodeExecutor executor = new NodeExecutor(run, new RecordingSleeper(() -> run.state(NODE_ID)), () -> false,
				fixedClock());
		ScriptedAgent primary = new ScriptedAgent("primary", () -> run.state(NODE_ID));

		assertThatThrownBy(() -> executor.execute(node, INPUT, primary, null, ALWAYS_PASS_ENTRY, ALWAYS_PASS_EXIT))
				.isInstanceOf(IllegalStateException.class);
	}

	/**
	 * A fake {@link Agent} driven by a queue of scripted outcomes (either a result to
	 * return or an exception to throw), recording the {@link NodeState} observed at the
	 * moment each call happens.
	 */
	private static final class ScriptedAgent implements Agent {

		private final String name;
		private final Deque<ScriptedOutcome> script = new ArrayDeque<>();
		private final List<NodeState> statesAtCall = new ArrayList<>();
		private final Supplier<NodeState> stateSupplier;
		private int callCount = 0;

		ScriptedAgent(String name, Supplier<NodeState> stateSupplier) {
			this.name = name;
			this.stateSupplier = stateSupplier;
		}

		void willReturn(AgentResult result) {
			script.add(new ScriptedOutcome(result, null));
		}

		void willThrow(RuntimeException exception) {
			script.add(new ScriptedOutcome(null, exception));
		}

		@Override
		public AgentResult execute(AgentInput input) {
			callCount++;
			statesAtCall.add(stateSupplier.get());
			ScriptedOutcome outcome = script.poll();
			if (outcome == null) {
				throw new IllegalStateException("No scripted outcome queued for agent " + name);
			}
			if (outcome.exception() != null) {
				throw outcome.exception();
			}
			return outcome.result();
		}

		@Override
		public String name() {
			return name;
		}

		List<NodeState> statesAtCall() {
			return statesAtCall;
		}

		int callCount() {
			return callCount;
		}

		private record ScriptedOutcome(AgentResult result, RuntimeException exception) {
		}
	}

	/**
	 * A fake {@link Sleeper} that never actually sleeps, recording each requested
	 * duration and the {@link NodeState} observed at the moment it was called.
	 */
	private static final class RecordingSleeper implements Sleeper {

		private final Supplier<NodeState> stateSupplier;
		private final List<Duration> durations = new ArrayList<>();
		private final List<NodeState> statesAtSleep = new ArrayList<>();
		private boolean throwInterruptedOnNextSleep = false;

		RecordingSleeper(Supplier<NodeState> stateSupplier) {
			this.stateSupplier = stateSupplier;
		}

		void throwInterruptedOnNextSleep() {
			this.throwInterruptedOnNextSleep = true;
		}

		@Override
		public void sleep(Duration duration) throws InterruptedException {
			statesAtSleep.add(stateSupplier.get());
			durations.add(duration);
			if (throwInterruptedOnNextSleep) {
				throwInterruptedOnNextSleep = false;
				throw new InterruptedException("simulated interrupt");
			}
		}

		List<Duration> durations() {
			return durations;
		}

		List<NodeState> statesAtSleep() {
			return statesAtSleep;
		}
	}
}
