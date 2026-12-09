package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
class WorkflowCoordinatorTest {

	private static final Duration NO_BACKOFF = Duration.ZERO;

	// ---- helpers -------------------------------------------------------------------

	private static Clock fixedClock() {
		return Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneId.of("UTC"));
	}

	private static Sleeper noOpSleeper() {
		return duration -> {
		};
	}

	private static Artifact artifact(String id, String content) {
		return Artifact.of(id, 1, "test", content);
	}

	private static Agent agent(String name, Function<AgentInput, AgentResult> behavior) {
		return new Agent() {
			@Override
			public AgentResult execute(AgentInput input) {
				return behavior.apply(input);
			}

			@Override
			public String name() {
				return name;
			}
		};
	}

	private static Agent succeedingAgent(String name, String... outputArtifactIds) {
		return agent(name, input -> new AgentResult(
				List.of(outputArtifactIds).stream().map(id -> artifact(id, name)).toList(), name + " done"));
	}

	private static Agent failingAgent(String name, String message) {
		return agent(name, input -> {
			throw new RuntimeException(message);
		});
	}

	private static Agent countingAgent(String name, AtomicInteger callCount) {
		return agent(name, input -> {
			callCount.incrementAndGet();
			return new AgentResult(List.of(), name + " done");
		});
	}

	/** Waits at the barrier so two agents fail at the same moment, then throws. */
	private static Agent failAtBarrier(String name, CyclicBarrier barrier, AtomicInteger passedBarrier) {
		return agent(name, input -> {
			awaitBarrier(barrier);
			passedBarrier.incrementAndGet();
			throw new RuntimeException(name + " failed");
		});
	}

	private static void awaitBarrier(CyclicBarrier barrier) {
		try {
			barrier.await(5, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("interrupted while waiting at the barrier", e);
		}
		catch (BrokenBarrierException | TimeoutException e) {
			throw new IllegalStateException("branches did not reach the barrier together", e);
		}
	}

	private static void awaitOrFail(CountDownLatch latch) {
		try {
			assertThat(latch.await(8, TimeUnit.SECONDS))
					.as("latch should have been released - agents may have run sequentially instead of in parallel")
					.isTrue();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError("interrupted while waiting for latch", e);
		}
	}

	/** A -> B, C -> D diamond, using agent names "agentA".."agentD" by default. */
	private static WorkflowDefinition diamond(RetryPolicy retryPolicy) {
		return diamond(retryPolicy, "agentA", "agentB", "agentC", "agentD", null);
	}

	private static WorkflowDefinition diamond(RetryPolicy retryPolicy, String agentA, String agentB, String agentC,
											  String agentD, String bFallback) {
		WorkflowNode a = new WorkflowNode("A", agentA, Set.of(), false, retryPolicy, null);
		WorkflowNode b = new WorkflowNode("B", agentB, Set.of("A"), false, retryPolicy, bFallback);
		WorkflowNode c = new WorkflowNode("C", agentC, Set.of("A"), false, retryPolicy, null);
		WorkflowNode d = new WorkflowNode("D", agentD, Set.of("B", "C"), false, retryPolicy, null);
		return new WorkflowDefinition(List.of(a, b, c, d));
	}

	private static CoordinatorConfig config(Map<String, Agent> agents, ExecutorService workers,
											BooleanSupplier killSwitch, int failureThreshold) {
		return config(agents, Map.of(), Map.of(), workers, killSwitch, failureThreshold);
	}

	private static CoordinatorConfig config(Map<String, Agent> agents, Map<String, EntryGate> entryGates,
											Map<String, ExitGate> exitGates, ExecutorService workers, BooleanSupplier killSwitch,
											int failureThreshold) {
		return config(agents, entryGates, exitGates, workers, noOpSleeper(), fixedClock(), killSwitch,
				failureThreshold);
	}

	private static CoordinatorConfig config(Map<String, Agent> agents, Map<String, EntryGate> entryGates,
											Map<String, ExitGate> exitGates, ExecutorService workers, Sleeper sleeper, Clock clock,
											BooleanSupplier killSwitch, int failureThreshold) {
		return new CoordinatorConfig(agents, entryGates, exitGates, workers, sleeper, clock, killSwitch,
				failureThreshold);
	}

	// ---- tests -----------------------------------------------------------------------

	@Test
	void allNodesSucceedAndDReceivesUpstreamAndInitialArtifacts() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			Agent a = succeedingAgent("agentA", "a-out");
			Agent b = succeedingAgent("agentB", "b-out");
			Agent c = succeedingAgent("agentC", "c-out");
			AtomicBoolean dSawExpectedInputs = new AtomicBoolean(false);
			Agent d = agent("agentD", input -> {
				dSawExpectedInputs.set(input.inputs().keySet().containsAll(Set.of("init", "b-out", "c-out"))
						&& !input.inputs().containsKey("a-out"));
				return new AgentResult(List.of(), "D done");
			});

			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
					config(Map.of("agentA", a, "agentB", b, "agentC", c, "agentD", d), pool, () -> false, 99));

			RunReport report = coordinator.run(Map.of("init", artifact("init", "seed")));

			assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
			assertThat(report.finalStates()).containsEntry("A", NodeState.SUCCEEDED)
					.containsEntry("B", NodeState.SUCCEEDED).containsEntry("C", NodeState.SUCCEEDED)
					.containsEntry("D", NodeState.SUCCEEDED);
			assertThat(dSawExpectedInputs).isTrue();
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void bAndCRunGenuinelyInParallel() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			CountDownLatch bStarted = new CountDownLatch(1);
			CountDownLatch cStarted = new CountDownLatch(1);

			Agent a = succeedingAgent("agentA");
			Agent b = agent("agentB", input -> {
				bStarted.countDown();
				awaitOrFail(cStarted);
				return new AgentResult(List.of(), "B done");
			});
			Agent c = agent("agentC", input -> {
				cStarted.countDown();
				awaitOrFail(bStarted);
				return new AgentResult(List.of(), "C done");
			});
			Agent d = succeedingAgent("agentD");

			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
					config(Map.of("agentA", a, "agentB", b, "agentC", c, "agentD", d), pool, () -> false, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void dStartsOnlyAfterBothBAndCFinish() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			AtomicInteger sequence = new AtomicInteger(0);
			AtomicInteger bEndSeq = new AtomicInteger(-1);
			AtomicInteger cEndSeq = new AtomicInteger(-1);
			AtomicInteger dStartSeq = new AtomicInteger(-1);

			Agent a = succeedingAgent("agentA");
			Agent b = agent("agentB", input -> {
				bEndSeq.set(sequence.incrementAndGet());
				return new AgentResult(List.of(), "B done");
			});
			Agent c = agent("agentC", input -> {
				cEndSeq.set(sequence.incrementAndGet());
				return new AgentResult(List.of(), "C done");
			});
			Agent d = agent("agentD", input -> {
				dStartSeq.set(sequence.incrementAndGet());
				return new AgentResult(List.of(), "D done");
			});

			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
					config(Map.of("agentA", a, "agentB", b, "agentC", c, "agentD", d), pool, () -> false, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
			assertThat(dStartSeq.get()).isGreaterThan(bEndSeq.get());
			assertThat(dStartSeq.get()).isGreaterThan(cEndSeq.get());
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void bFailsAfterRetriesSkipsDButLetsSucceedingSiblingFinish() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			Agent a = succeedingAgent("agentA");
			Agent b = failingAgent("agentB", "b blew up");
			Agent c = succeedingAgent("agentC");
			AtomicInteger dCallCount = new AtomicInteger(0);
			Agent d = countingAgent("agentD", dCallCount);

			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(2, NO_BACKOFF)),
					config(Map.of("agentA", a, "agentB", b, "agentC", c, "agentD", d), pool, () -> false, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.FAILED);
			assertThat(report.finalStates()).containsEntry("A", NodeState.SUCCEEDED)
					.containsEntry("B", NodeState.FAILED).containsEntry("C", NodeState.SUCCEEDED)
					.containsEntry("D", NodeState.SKIPPED);
			assertThat(dCallCount.get()).isZero();
			// D was skipped by cascade and never dispatched, so it never produced an outcome.
			assertThat(report.outcomes()).containsOnlyKeys("A", "B", "C");
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void entryGateFailureOnBSkipsBAndDButLetsCSucceed() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			Agent a = succeedingAgent("agentA");
			Agent b = failingAgent("agentB", "should never be called");
			Agent c = succeedingAgent("agentC");
			Agent d = failingAgent("agentD", "should never be called");
			EntryGate blockB = input -> GateResult.fail("blocked for review");

			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
					config(Map.of("agentA", a, "agentB", b, "agentC", c, "agentD", d), Map.of("B", blockB), Map.of(),
							pool, () -> false, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.INCOMPLETE);
			assertThat(report.finalStates()).containsEntry("A", NodeState.SUCCEEDED)
					.containsEntry("B", NodeState.SKIPPED).containsEntry("C", NodeState.SUCCEEDED)
					.containsEntry("D", NodeState.SKIPPED);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void circuitBreakerTripsAfterConsecutiveFailuresAndStopsRemainingRoots() {
		ExecutorService pool = Executors.newFixedThreadPool(1);
		try {
			WorkflowNode n1 = new WorkflowNode("N1", "agentFail1", Set.of(), false, new RetryPolicy(1, NO_BACKOFF),
					null);
			WorkflowNode n2 = new WorkflowNode("N2", "agentFail2", Set.of(), false, new RetryPolicy(1, NO_BACKOFF),
					null);
			WorkflowNode n3 = new WorkflowNode("N3", "agentOk3", Set.of(), false, new RetryPolicy(1, NO_BACKOFF),
					null);
			WorkflowNode n4 = new WorkflowNode("N4", "agentOk4", Set.of(), false, new RetryPolicy(1, NO_BACKOFF),
					null);
			WorkflowDefinition definition = new WorkflowDefinition(List.of(n1, n2, n3, n4));

			AtomicInteger n3Calls = new AtomicInteger(0);
			AtomicInteger n4Calls = new AtomicInteger(0);
			Map<String, Agent> agents = Map.of(
					"agentFail1", failingAgent("agentFail1", "fail-1"),
					"agentFail2", failingAgent("agentFail2", "fail-2"),
					"agentOk3", countingAgent("agentOk3", n3Calls),
					"agentOk4", countingAgent("agentOk4", n4Calls));

			WorkflowCoordinator coordinator = new WorkflowCoordinator(definition,
					config(agents, pool, () -> false, 2));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.SAFE_STOPPED);
			assertThat(report.finalStates()).containsEntry("N1", NodeState.FAILED)
					.containsEntry("N2", NodeState.FAILED).containsEntry("N3", NodeState.SAFE_STOPPED)
					.containsEntry("N4", NodeState.SAFE_STOPPED);
			assertThat(n3Calls.get()).isZero();
			assertThat(n4Calls.get()).isZero();
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void killSwitchAlreadySetStopsEveryNodeWithoutCallingAnyAgent() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			AtomicInteger calls = new AtomicInteger(0);
			Agent a = countingAgent("agentA", calls);
			Agent b = countingAgent("agentB", calls);
			Agent c = countingAgent("agentC", calls);
			Agent d = countingAgent("agentD", calls);

			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
					config(Map.of("agentA", a, "agentB", b, "agentC", c, "agentD", d), pool, () -> true, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.SAFE_STOPPED);
			assertThat(report.finalStates().values()).containsOnly(NodeState.SAFE_STOPPED);
			assertThat(calls.get()).isZero();
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void killSwitchSetFromInsideAgentStopsDownstreamNodes() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			AtomicBoolean killSwitch = new AtomicBoolean(false);
			Agent a = agent("agentA", input -> {
				killSwitch.set(true);
				return new AgentResult(List.of(), "A done");
			});
			AtomicInteger downstreamCalls = new AtomicInteger(0);
			Agent b = countingAgent("agentB", downstreamCalls);
			Agent c = countingAgent("agentC", downstreamCalls);
			Agent d = countingAgent("agentD", downstreamCalls);

			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
					config(Map.of("agentA", a, "agentB", b, "agentC", c, "agentD", d), pool, killSwitch::get, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.SAFE_STOPPED);
			assertThat(report.finalStates()).containsEntry("A", NodeState.SUCCEEDED)
					.containsEntry("B", NodeState.SAFE_STOPPED).containsEntry("C", NodeState.SAFE_STOPPED)
					.containsEntry("D", NodeState.SAFE_STOPPED);
			assertThat(downstreamCalls.get()).isZero();
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void constructorRejectsNodeWithUnknownAgentName() {
		ExecutorService pool = Executors.newFixedThreadPool(1);
		try {
			WorkflowNode orphan = new WorkflowNode("A", "ghost-agent", Set.of(), false,
					new RetryPolicy(1, NO_BACKOFF), null);
			WorkflowDefinition definition = new WorkflowDefinition(List.of(orphan));
			CoordinatorConfig cfg = config(Map.of(), pool, () -> false, 1);

			assertThatThrownBy(() -> new WorkflowCoordinator(definition, cfg))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("A")
					.hasMessageContaining("ghost-agent");
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void unexpectedExceptionEscapingAWorkerStillProducesAnOutcomeAndTerminatesTheRun() {
		ExecutorService pool = Executors.newFixedThreadPool(1);
		try {
			WorkflowNode node = new WorkflowNode("A", "agentA", Set.of(), false, new RetryPolicy(1, NO_BACKOFF),
					null);
			WorkflowDefinition definition = new WorkflowDefinition(List.of(node));
			Agent a = succeedingAgent("agentA");
			Clock brokenClock = new Clock() {
				@Override
				public ZoneId getZone() {
					return ZoneId.of("UTC");
				}

				@Override
				public Clock withZone(ZoneId zone) {
					return this;
				}

				@Override
				public Instant instant() {
					throw new RuntimeException("clock exploded");
				}
			};

			WorkflowCoordinator coordinator = new WorkflowCoordinator(definition,
					config(Map.of("agentA", a), Map.of(), Map.of(), pool, noOpSleeper(), brokenClock, () -> false,
							99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.FAILED);
			assertThat(report.outcomes()).containsKey("A");
			NodeOutcome outcome = report.outcomes().get("A");
			assertThat(outcome.status()).isEqualTo(NodeOutcome.Status.FAILED);
			assertThat(outcome.reason()).isEqualTo("executor error: clock exploded");
			assertThat(report.finalStates()).containsEntry("A", NodeState.FAILED);
		} finally {
			pool.shutdownNow();
		}
	}

	// ---- new tests: concurrency, hangs and status ----------------------------------------

	@RepeatedTest(50)
	void bothBranchesFailingAtTheSameMomentSkipDWithoutHanging() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			CyclicBarrier barrier = new CyclicBarrier(2);
			AtomicInteger passedBarrier = new AtomicInteger(0);
			AtomicInteger dCalls = new AtomicInteger(0);

			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
					config(Map.of("agentA", succeedingAgent("agentA"),
							"agentB", failAtBarrier("agentB", barrier, passedBarrier),
							"agentC", failAtBarrier("agentC", barrier, passedBarrier),
							"agentD", countingAgent("agentD", dCalls)), pool, () -> false, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(passedBarrier.get()).as("B and C must really have failed together").isEqualTo(2);
			assertThat(report.status()).isEqualTo(RunStatus.FAILED);
			assertThat(report.finalStates()).containsEntry("B", NodeState.FAILED)
					.containsEntry("C", NodeState.FAILED).containsEntry("D", NodeState.SKIPPED);
			assertThat(dCalls.get()).isZero();
		} finally {
			pool.shutdownNow();
		}
	}

	@RepeatedTest(200)
	void dAlwaysReceivesBothUpstreamArtifacts() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			AtomicReference<Set<String>> dInputKeys = new AtomicReference<>(Set.of());
			Agent d = agent("agentD", input -> {
				dInputKeys.set(Set.copyOf(input.inputs().keySet()));
				return new AgentResult(List.of(), "D done");
			});

			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
					config(Map.of("agentA", succeedingAgent("agentA"),
							"agentB", succeedingAgent("agentB", "b-out"),
							"agentC", succeedingAgent("agentC", "c-out"),
							"agentD", d), pool, () -> false, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
			assertThat(dInputKeys.get()).contains("b-out", "c-out");
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void poolThatRejectsTheTaskStopsTheRunInsteadOfHanging() {
		ExecutorService pool = Executors.newFixedThreadPool(2);
		pool.shutdown();
		AtomicInteger calls = new AtomicInteger(0);

		WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
				config(Map.of("agentA", countingAgent("agentA", calls), "agentB", countingAgent("agentB", calls),
								"agentC", countingAgent("agentC", calls), "agentD", countingAgent("agentD", calls)), pool,
						() -> false, 99));

		RunReport report = coordinator.run(Map.of());

		assertThat(report.status()).isEqualTo(RunStatus.SAFE_STOPPED);
		assertThat(report.finalStates().values()).containsOnly(NodeState.SAFE_STOPPED);
		assertThat(report.outcomes().get("A").reason()).contains("rejected");
		assertThat(calls.get()).isZero();
	}

	@Test
	void errorEscapingAnAgentMarksTheNodeFailedAndTerminatesTheRun() {
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Agent explosive = agent("agentA", input -> {
				throw new LinkageError("simulated fatal error");
			});

			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
					config(Map.of("agentA", explosive, "agentB", succeedingAgent("agentB"),
									"agentC", succeedingAgent("agentC"), "agentD", succeedingAgent("agentD")), pool,
							() -> false, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.FAILED);
			assertThat(report.finalStates()).containsEntry("A", NodeState.FAILED)
					.containsEntry("B", NodeState.SKIPPED).containsEntry("C", NodeState.SKIPPED)
					.containsEntry("D", NodeState.SKIPPED);
			assertThat(report.outcomes().get("A").reason()).isEqualTo("worker error: LinkageError");
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void killSwitchFlippedByTheLastNodeStillReportsSucceeded() {
		ExecutorService pool = Executors.newFixedThreadPool(1);
		try {
			AtomicBoolean killSwitch = new AtomicBoolean(false);
			WorkflowNode only = new WorkflowNode("A", "agentA", Set.of(), false, new RetryPolicy(1, NO_BACKOFF),
					null);
			Agent flipsSwitch = agent("agentA", input -> {
				killSwitch.set(true);
				return new AgentResult(List.of(), "A done");
			});

			WorkflowCoordinator coordinator = new WorkflowCoordinator(new WorkflowDefinition(List.of(only)),
					config(Map.of("agentA", flipsSwitch), pool, killSwitch::get, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
			assertThat(report.finalStates()).containsEntry("A", NodeState.SUCCEEDED);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void breakerTrippingOnTheOnlyNodeReportsFailedNotSafeStopped() {
		ExecutorService pool = Executors.newFixedThreadPool(1);
		try {
			WorkflowNode only = new WorkflowNode("A", "agentA", Set.of(), false, new RetryPolicy(1, NO_BACKOFF),
					null);

			WorkflowCoordinator coordinator = new WorkflowCoordinator(new WorkflowDefinition(List.of(only)),
					config(Map.of("agentA", failingAgent("agentA", "boom")), pool, () -> false, 1));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.status()).isEqualTo(RunStatus.FAILED);
			assertThat(report.finalStates()).containsEntry("A", NodeState.FAILED);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void reportMapsAreInTopologicalOrder() {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			WorkflowCoordinator coordinator = new WorkflowCoordinator(diamond(new RetryPolicy(1, NO_BACKOFF)),
					config(Map.of("agentA", succeedingAgent("agentA"), "agentB", succeedingAgent("agentB"),
									"agentC", succeedingAgent("agentC"), "agentD", succeedingAgent("agentD")), pool,
							() -> false, 99));

			RunReport report = coordinator.run(Map.of());

			assertThat(report.finalStates().keySet()).containsExactly("A", "B", "C", "D");
			assertThat(report.outcomes().keySet()).containsExactly("A", "B", "C", "D");
		} finally {
			pool.shutdownNow();
		}
	}
}