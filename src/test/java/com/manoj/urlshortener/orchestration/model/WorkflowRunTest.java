package com.manoj.urlshortener.orchestration.model;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowRunTest {

	private static final RetryPolicy DEFAULT_RETRY = new RetryPolicy(1, Duration.ZERO);

	private WorkflowDefinition diamond;
	private WorkflowRun run;

	@BeforeEach
	void setUp() {
		WorkflowNode a = node("A");
		WorkflowNode b = node("B", "A");
		WorkflowNode c = node("C", "A");
		WorkflowNode d = node("D", "B", "C");
		diamond = new WorkflowDefinition(List.of(a, b, c, d));
		run = new WorkflowRun(diamond);
	}

	private static WorkflowNode node(String id, String... dependsOn) {
		return new WorkflowNode(id, "agent-" + id, Set.of(dependsOn), false, DEFAULT_RETRY, null);
	}

	private static void succeed(WorkflowRun run, String nodeId) {
		run.transition(nodeId, NodeState.READY);
		run.transition(nodeId, NodeState.RUNNING);
		run.transition(nodeId, NodeState.SUCCEEDED);
	}

	@Test
	void allNodesStartPending() {
		for (String nodeId : diamond.topologicalOrder()) {
			assertThat(run.state(nodeId)).isEqualTo(NodeState.PENDING);
		}
	}

	@Test
	void onlyRootIsReadyInitially() {
		assertThat(run.readyNodes()).containsExactly("A");
	}

	@Test
	void bothBranchesBecomeReadyAfterRootSucceeds() {
		succeed(run, "A");

		assertThat(run.readyNodes()).containsExactly("B", "C");
	}

	@Test
	void joinNodeIsNotReadyUntilBothBranchesSucceed() {
		succeed(run, "A");
		succeed(run, "B");

		assertThat(run.readyNodes()).doesNotContain("D").containsExactly("C");

		succeed(run, "C");

		assertThat(run.readyNodes()).containsExactly("D");
	}

	@Test
	void illegalTransitionThrowsAndLeavesStateUnchanged() {
		assertThatThrownBy(() -> run.transition("A", NodeState.SUCCEEDED))
				.isInstanceOf(IllegalStateTransitionException.class);

		assertThat(run.state("A")).isEqualTo(NodeState.PENDING);
	}

	@Test
	void transitionReturnsPreviousState() {
		NodeState previous = run.transition("A", NodeState.READY);

		assertThat(previous).isEqualTo(NodeState.PENDING);
		assertThat(run.state("A")).isEqualTo(NodeState.READY);
	}

	@Test
	void stateThrowsForUnknownNodeId() {
		assertThatThrownBy(() -> run.state("missing")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void transitionThrowsForUnknownNodeId() {
		assertThatThrownBy(() -> run.transition("missing", NodeState.READY))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void snapshotIsImmutableAndReflectsStateAtCallTime() {
		run.transition("A", NodeState.READY);

		Map<String, NodeState> snapshot = run.snapshot();

		assertThat(snapshot.get("A")).isEqualTo(NodeState.READY);
		assertThatThrownBy(() -> snapshot.put("A", NodeState.RUNNING))
				.isInstanceOf(UnsupportedOperationException.class);

		run.transition("A", NodeState.RUNNING);
		assertThat(snapshot.get("A")).isEqualTo(NodeState.READY);
	}

	@Test
	void isCompleteIsFalseUntilAllNodesTerminateSuccessfullyOrAreSkipped() {
		assertThat(run.isComplete()).isFalse();

		succeed(run, "A");
		succeed(run, "B");
		succeed(run, "C");
		assertThat(run.isComplete()).isFalse();

		succeed(run, "D");
		assertThat(run.isComplete()).isTrue();
	}

	@Test
	void claimReadyNodesMovesThemToReadyAndSecondCallClaimsNothing() {
		assertThat(run.claimReadyNodes()).containsExactly("A");
		assertThat(run.state("A")).isEqualTo(NodeState.READY);
		assertThat(run.claimReadyNodes()).isEmpty();
	}

	@Test
	void claimReadyNodesWithPredicateLeavesIneligibleNodesPending() {
		succeed(run, "A");

		assertThat(run.claimReadyNodes(id -> id.equals("B"))).containsExactly("B");
		assertThat(run.state("C")).isEqualTo(NodeState.PENDING);
		assertThat(run.claimReadyNodes()).containsExactly("C");
	}

	@Test
	void skipIfPendingSkipsOnceAndReportsWhetherItSkipped() {
		assertThat(run.skipIfPending("D")).isTrue();
		assertThat(run.state("D")).isEqualTo(NodeState.SKIPPED);
		assertThat(run.skipIfPending("D")).isFalse();
	}

	@Test
	void skipIfPendingLeavesNonPendingNodesUntouched() {
		run.transition("A", NodeState.READY);

		assertThat(run.skipIfPending("A")).isFalse();
		assertThat(run.state("A")).isEqualTo(NodeState.READY);
	}

	@RepeatedTest(100)
	void concurrentSkipIfPendingLetsExactlyOneCallerWin() throws Exception {
		CountDownLatch startLatch = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Callable<Boolean> task = () -> {
				await(startLatch);
				return run.skipIfPending("D");
			};
			Future<Boolean> first = executor.submit(task);
			Future<Boolean> second = executor.submit(task);
			startLatch.countDown();

			assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)))
					.containsExactlyInAnyOrder(true, false);
		}
		finally {
			executor.shutdownNow();
		}
	}

	@RepeatedTest(100)
	void concurrentlyFinishingBothBranchesLetsExactlyOneThreadClaimJoinNode() throws Exception {
		succeed(run, "A");
		assertThat(run.claimReadyNodes()).containsExactly("B", "C");

		CountDownLatch startLatch = new CountDownLatch(1);
		CountDownLatch readyLatch = new CountDownLatch(2);
		ExecutorService executor = Executors.newFixedThreadPool(2);
		List<String> claimedByThreads = new ArrayList<>();
		try {
			Future<List<String>> fromB = executor.submit(() -> finishAndClaim("B", startLatch, readyLatch));
			Future<List<String>> fromC = executor.submit(() -> finishAndClaim("C", startLatch, readyLatch));

			assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
			startLatch.countDown();

			claimedByThreads.addAll(fromB.get(5, TimeUnit.SECONDS));
			claimedByThreads.addAll(fromC.get(5, TimeUnit.SECONDS));
		}
		finally {
			executor.shutdownNow();
		}

		assertThat(claimedByThreads).containsExactly("D");
		assertThat(run.state("D")).isEqualTo(NodeState.READY);
	}

	private List<String> finishAndClaim(String nodeId, CountDownLatch startLatch, CountDownLatch readyLatch) {
		readyLatch.countDown();
		await(startLatch);
		run.transition(nodeId, NodeState.RUNNING);
		run.transition(nodeId, NodeState.SUCCEEDED);
		return run.claimReadyNodes();
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await();
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	private record Seen(String nodeId, NodeState from, NodeState to) {
	}

	private List<Seen> listenTo(WorkflowRun target) {
		List<Seen> seen = Collections.synchronizedList(new ArrayList<>());
		target.setTransitionListener((nodeId, from, to) -> seen.add(new Seen(nodeId, from, to)));
		return seen;
	}

	@Test
	void listenerIsToldAboutTransitionClaimAndSkip() {
		List<Seen> seen = listenTo(run);

		run.transition("A", NodeState.READY);
		run.skipIfPending("D");
		run.transition("A", NodeState.RUNNING);

		assertThat(seen).containsExactly(new Seen("A", NodeState.PENDING, NodeState.READY),
				new Seen("D", NodeState.PENDING, NodeState.SKIPPED),
				new Seen("A", NodeState.READY, NodeState.RUNNING));
	}

	@Test
	void claimReadyNodesReportsEachClaimedNode() {
		succeed(run, "A");
		List<Seen> seen = listenTo(run);

		run.claimReadyNodes();

		assertThat(seen).containsExactly(new Seen("B", NodeState.PENDING, NodeState.READY),
				new Seen("C", NodeState.PENDING, NodeState.READY));
	}

	@Test
	void illegalTransitionAndNoOpSkipDoNotCallTheListener() {
		succeed(run, "A");
		List<Seen> seen = listenTo(run);

		assertThatThrownBy(() -> run.transition("A", NodeState.RUNNING))
				.isInstanceOf(IllegalStateTransitionException.class);
		assertThat(run.skipIfPending("A")).isFalse();

		assertThat(seen).isEmpty();
	}

	@Test
	void nullListenerIsRejected() {
		assertThatThrownBy(() -> run.setTransitionListener(null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void throwingListenerKeepsTheStateChangeAndPropagates() {
		run.setTransitionListener((nodeId, from, to) -> {
			throw new IllegalStateException("audit down");
		});

		assertThatThrownBy(() -> run.transition("A", NodeState.READY)).isInstanceOf(IllegalStateException.class)
				.hasMessage("audit down");
		assertThat(run.state("A")).isEqualTo(NodeState.READY);
	}

	@RepeatedTest(50)
	@org.junit.jupiter.api.Timeout(10)
	void concurrentClaimsAreReportedExactlyOnceEach() throws Exception {
		WorkflowNode root = node("R");
		List<WorkflowNode> nodes = new ArrayList<>(List.of(root));
		for (int i = 0; i < 20; i++) {
			nodes.add(node("N" + i, "R"));
		}
		WorkflowRun big = new WorkflowRun(new WorkflowDefinition(nodes));
		succeed(big, "R");
		List<Seen> seen = listenTo(big);

		int threads = 8;
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			List<Future<?>> futures = new ArrayList<>();
			for (int t = 0; t < threads; t++) {
				futures.add(pool.submit(() -> {
					start.await();
					big.claimReadyNodes();
					return null;
				}));
			}
			start.countDown();
			for (Future<?> f : futures) {
				f.get(5, TimeUnit.SECONDS);
			}
		} finally {
			pool.shutdownNow();
		}

		assertThat(seen).hasSize(20).allMatch(s -> s.from() == NodeState.PENDING && s.to() == NodeState.READY);
		assertThat(seen.stream().map(Seen::nodeId).distinct()).hasSize(20);
	}
}
