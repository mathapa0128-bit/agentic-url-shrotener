package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;
import com.manoj.urlshortener.orchestration.approval.ApprovalChoice;
import com.manoj.urlshortener.orchestration.approval.ApprovalResponse;
import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.RetryPolicy;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import com.manoj.urlshortener.orchestration.replan.ArtifactUpdateBoard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** A changed input artifact makes the run redo the work that used the old version. */
@Timeout(20)
class WorkflowCoordinatorReplanTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
	private static final RetryPolicy ONE_TRY = new RetryPolicy(1, Duration.ZERO);

	private final InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
	private final ArtifactUpdateBoard updates = new ArtifactUpdateBoard();
	private final ApprovalBoard approvals = new ApprovalBoard();
	private final ExecutorService runner = Executors.newSingleThreadExecutor();
	private final ExecutorService workers = Executors.newFixedThreadPool(2);
	/** What each node saw of the requirements, in the order the runs happened, e.g. "A:v1". */
	private final List<String> seen = new CopyOnWriteArrayList<>();

	@AfterEach
	void shutDown() {
		runner.shutdownNow();
		workers.shutdownNow();
	}

	private static Artifact requirements(int version, String content) {
		return Artifact.of("requirements", version, "user", content);
	}

	private Agent agent(String id, Runnable extra) {
		return new Agent() {
			@Override
			public AgentResult execute(AgentInput input) {
				seen.add(id + ":" + input.inputs().get("requirements").content());
				extra.run();
				return new AgentResult(List.of(), id + " done");
			}

			@Override
			public String name() {
				return "agent-" + id;
			}
		};
	}

	/** A -> B -> C, where B is the node a test usually holds still. */
	private static WorkflowDefinition chain(boolean bNeedsApproval) {
		return new WorkflowDefinition(List.of(new WorkflowNode("A", "agent-A", Set.of(), false, ONE_TRY, null),
				new WorkflowNode("B", "agent-B", Set.of("A"), bNeedsApproval, ONE_TRY, null),
				new WorkflowNode("C", "agent-C", Set.of("B"), false, ONE_TRY, null)));
	}

	private CompletableFuture<RunReport> start(WorkflowDefinition definition, Map<String, Agent> agents,
			int maxReplans, java.util.function.BooleanSupplier kill) {
		CoordinatorConfig config = new CoordinatorConfig(agents, Map.of(), Map.of(), workers, d -> {
		}, CLOCK, kill, 5, log, null, null, new ApprovalConfig(approvals, Duration.ofSeconds(30), 1),
				new ReplanConfig(updates, maxReplans));
		return CompletableFuture.supplyAsync(() -> new WorkflowCoordinator(definition, config).run("run-1",
				Map.of("requirements", requirements(1, "v1"))), runner);
	}

	private List<AuditEvent> replans() {
		return log.events("run-1").stream().filter(e -> e.type() == AuditEventType.REPLAN).toList();
	}

	private void awaitReplanEvents(int count) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (replans().size() < count) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("expected " + count + " re-plan events, saw " + replans().size());
			}
			Thread.yield();
		}
	}

	private static void await(CountDownLatch latch) {
		try {
			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	/** An agent action that blocks only the first time it runs, until the test lets it go. */
	private Runnable holdFirstRun(CountDownLatch started, CountDownLatch release) {
		AtomicBoolean first = new AtomicBoolean(true);
		return () -> {
			if (first.getAndSet(false)) {
				started.countDown();
				await(release);
			}
		};
	}

	private Map<String, Agent> agents(Runnable bAction, Runnable cAction) {
		Map<String, Agent> agents = new HashMap<>();
		agents.put("agent-A", agent("A", () -> {
		}));
		agents.put("agent-B", agent("B", bAction));
		agents.put("agent-C", agent("C", cAction));
		return agents;
	}

	private static List<String> only(List<String> all, String prefix) {
		return all.stream().filter(s -> s.startsWith(prefix)).toList();
	}

	@Test
	void updateWhileANodeIsRunningRedoesFinishedWorkAndDiscardsTheStaleResult() throws Exception {
		CountDownLatch bStarted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CompletableFuture<RunReport> future = start(chain(false),
				agents(holdFirstRun(bStarted, release), () -> {
				}), 3, () -> false);

		await(bStarted);
		assertThat(updates.submit("run-1", requirements(2, "v2"))).isTrue();
		awaitReplanEvents(1);
		release.countDown();
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(only(seen, "A")).containsExactly("A:v1", "A:v2");
		assertThat(only(seen, "B")).containsExactly("B:v1", "B:v2");
		assertThat(only(seen, "C")).containsExactly("C:v2");
		assertThat(report.artifacts().get("requirements").content()).isEqualTo("v2");
		AuditEvent first = replans().get(0);
		assertThat(first.details()).containsEntry("outcome", "APPLIED").containsEntry("reset", "A")
				.containsEntry("runningWillBeDiscarded", "B").containsEntry("replan", "1");
		assertThat(replans().get(1).details()).containsEntry("outcome", "RESET_AFTER_RUN");
		assertThat(log.verify("run-1", report.auditHeadHash()).valid()).isTrue();
	}

	@Test
	void updateWhileTheLastNodeRunsRedoesTheWholeChain() throws Exception {
		CountDownLatch cStarted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CompletableFuture<RunReport> future = start(chain(false), agents(() -> {
		}, holdFirstRun(cStarted, release)), 3, () -> false);

		await(cStarted);
		updates.submit("run-1", requirements(2, "v2"));
		awaitReplanEvents(1);
		release.countDown();
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(only(seen, "A")).containsExactly("A:v1", "A:v2");
		assertThat(only(seen, "B")).containsExactly("B:v1", "B:v2");
		assertThat(only(seen, "C")).containsExactly("C:v1", "C:v2");
		assertThat(replans().get(0).details()).containsEntry("reset", "A,B").containsEntry("runningWillBeDiscarded",
				"C");
	}

	@Test
	void updateWhileANodeWaitsForApprovalAsksTheHumanAgain() throws Exception {
		CompletableFuture<RunReport> future = start(chain(true), agents(() -> {
		}, () -> {
		}), 3, () -> false);

		awaitApproval();
		updates.submit("run-1", requirements(2, "v2"));
		awaitReplanEvents(1);
		awaitApproval(); // B asks again once A has re-run
		approvals.decide("run-1", "B", new ApprovalResponse(ApprovalChoice.APPROVE, "alice", ""));
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(only(seen, "A")).containsExactly("A:v1", "A:v2");
		assertThat(only(seen, "B")).containsExactly("B:v2");
		assertThat(replans().get(0).details()).containsEntry("approvalsReasked", "B");
	}

	private void awaitApproval() {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (approvals.find("run-1", "B").isEmpty()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("B never asked for approval");
			}
			Thread.yield();
		}
	}

	@Test
	void badUpdatesAreRefusedAndRecordedWithoutDisturbingTheRun() throws Exception {
		CountDownLatch bStarted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CompletableFuture<RunReport> future = start(chain(false),
				agents(holdFirstRun(bStarted, release), () -> {
				}), 3, () -> false);

		await(bStarted);
		updates.submit("run-1", requirements(5, "v1")); // same content
		updates.submit("run-1", requirements(1, "other")); // version not higher
		updates.submit("run-1", Artifact.of("out", 1, "A", "pretend node output")); // claims a node as producer
		awaitReplanEvents(3);
		release.countDown();
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(replans()).extracting(e -> e.details().get("outcome")).containsOnly("REFUSED");
		assertThat(replans().get(0).details().get("reason")).contains("unchanged");
		assertThat(replans().get(1).details().get("reason")).contains("version");
		assertThat(replans().get(2).details().get("reason")).contains("produced by a node");
		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(only(seen, "A")).containsExactly("A:v1");
	}

	@Test
	void replanLimitStopsAFlappingInput() throws Exception {
		CountDownLatch bStarted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CompletableFuture<RunReport> future = start(chain(false),
				agents(holdFirstRun(bStarted, release), () -> {
				}), 1, () -> false);

		await(bStarted);
		updates.submit("run-1", requirements(2, "v2"));
		awaitReplanEvents(1);
		updates.submit("run-1", requirements(3, "v3"));
		awaitReplanEvents(2);
		release.countDown();
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(replans().get(1).details()).containsEntry("outcome", "REFUSED");
		assertThat(replans().get(1).details().get("reason")).contains("limit of 1");
		assertThat(report.artifacts().get("requirements").content()).isEqualTo("v2");
		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
	}

	@Test
	void updateAfterTheRunFinishedIsRefusedByTheBoard() throws Exception {
		RunReport report = start(chain(false), agents(() -> {
		}, () -> {
		}), 3, () -> false).get(10, TimeUnit.SECONDS);

		assertThat(report.status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(updates.submit("run-1", requirements(2, "v2"))).isFalse();
		assertThat(replans()).isEmpty();
	}

	@Test
	void updateIsIgnoredWhileTheRunIsStopping() throws Exception {
		AtomicBoolean kill = new AtomicBoolean();
		CountDownLatch bStarted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CompletableFuture<RunReport> future = start(chain(false),
				agents(holdFirstRun(bStarted, release), () -> {
				}), 3, kill::get);

		await(bStarted);
		kill.set(true);
		updates.submit("run-1", requirements(2, "v2"));
		awaitReplanEvents(1);
		release.countDown();
		RunReport report = future.get(10, TimeUnit.SECONDS);

		assertThat(replans().get(0).details()).containsEntry("outcome", "REFUSED");
		assertThat(replans().get(0).details().get("reason")).contains("stopping");
		assertThat(report.status()).isEqualTo(RunStatus.SAFE_STOPPED);
		assertThat(report.finalStates().get("C")).isEqualTo(NodeState.SAFE_STOPPED);
	}
}
