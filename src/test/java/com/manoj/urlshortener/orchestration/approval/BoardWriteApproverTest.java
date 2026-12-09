package com.manoj.urlshortener.orchestration.approval;

import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.AuditSink;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.policy.ChangeRequest;
import com.manoj.urlshortener.orchestration.policy.PolicyDecision;
import com.manoj.urlshortener.orchestration.policy.PolicyOutcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(20)
class BoardWriteApproverTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
	private static final PolicyDecision PENDING = PolicyDecision.requireApproval("protected-path", "needs a human");
	private static final ChangeRequest WRITE = ChangeRequest.write("src/secure/Key.java", "secret body");

	private final ApprovalBoard board = new ApprovalBoard();
	private final InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);
	private final AtomicBoolean stop = new AtomicBoolean();
	private final ExecutorService pool = Executors.newSingleThreadExecutor();

	@AfterEach
	void shutDown() {
		pool.shutdownNow();
	}

	private BoardWriteApprover approver(Duration timeout) {
		return new BoardWriteApprover(board, timeout, CLOCK, log, stop::get);
	}

	private CompletableFuture<PolicyDecision> resolveAsync(BoardWriteApprover approver) {
		return CompletableFuture.supplyAsync(() -> approver.resolve("run-1", "B", WRITE, PENDING), pool);
	}

	private void awaitPending() {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (board.find("run-1", "B").isEmpty()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("no approval was requested");
			}
			Thread.yield();
		}
	}

	private List<AuditEvent> decisions() {
		return log.events("run-1").stream().filter(e -> e.type() == AuditEventType.APPROVAL_DECISION).toList();
	}

	@Test
	void approvalAllowsTheChangeAndIsAudited() throws Exception {
		CompletableFuture<PolicyDecision> result = resolveAsync(approver(Duration.ofSeconds(30)));
		awaitPending();
		assertThat(board.find("run-1", "B").get().reason()).contains("WRITE 'src/secure/Key.java'")
				.contains("protected-path").doesNotContain("secret body");

		board.decide("run-1", "B", new ApprovalResponse(ApprovalChoice.APPROVE, "alice", "ok"));
		PolicyDecision decision = result.get(10, TimeUnit.SECONDS);

		assertThat(decision.outcome()).isEqualTo(PolicyOutcome.ALLOW);
		assertThat(decision.rule()).isEqualTo("approval");
		assertThat(decisions()).hasSize(1);
		assertThat(decisions().get(0).actor()).isEqualTo("alice");
		assertThat(decisions().get(0).details()).containsEntry("scope", "change").containsEntry("decision", "APPROVE")
				.containsEntry("path", "'src/secure/Key.java'");
	}

	@Test
	void rejectionAndRequestedChangesAreDeniedWithTheComment() throws Exception {
		for (ApprovalChoice choice : List.of(ApprovalChoice.REJECT, ApprovalChoice.REQUEST_CHANGES)) {
			CompletableFuture<PolicyDecision> result = resolveAsync(approver(Duration.ofSeconds(30)));
			awaitPending();
			board.decide("run-1", "B", new ApprovalResponse(choice, "alice", "not that file"));
			PolicyDecision decision = result.get(10, TimeUnit.SECONDS);

			assertThat(decision.outcome()).isEqualTo(PolicyOutcome.DENY);
			assertThat(decision.reason()).contains("alice").contains("not that file");
		}
	}

	@Test
	void unansweredRequestTimesOutDeniedAndWithdrawn() throws Exception {
		PolicyDecision decision = resolveAsync(approver(Duration.ofMillis(100))).get(10, TimeUnit.SECONDS);

		assertThat(decision.outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(decision.rule()).isEqualTo("approval-timeout");
		assertThat(board.pending()).isEmpty();
		assertThat(decisions().get(0).actor()).isEqualTo("system");
		assertThat(decisions().get(0).details()).containsEntry("decision", "TIMEOUT");
	}

	@Test
	void stopRequestedWhileWaitingDeniesAndWithdraws() throws Exception {
		CompletableFuture<PolicyDecision> result = resolveAsync(approver(Duration.ofSeconds(30)));
		awaitPending();
		stop.set(true);
		PolicyDecision decision = result.get(10, TimeUnit.SECONDS);

		assertThat(decision.outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(decision.rule()).isEqualTo("approval-stopped");
		assertThat(board.pending()).isEmpty();
	}

	@Test
	void approvalThatCannotBeAuditedIsDenied() throws Exception {
		AuditSink broken = new AuditSink() {
			@Override
			public AuditEvent record(String runId, String nodeId, AuditEventType type, String actor,
					Map<String, String> details) {
				throw new IllegalStateException("disk full");
			}

			@Override
			public String headHash(String runId) {
				return null;
			}
		};
		BoardWriteApprover noAudit = new BoardWriteApprover(board, Duration.ofSeconds(30), CLOCK, broken, stop::get);
		CompletableFuture<PolicyDecision> result = CompletableFuture
				.supplyAsync(() -> noAudit.resolve("run-1", "B", WRITE, PENDING), pool);
		awaitPending();
		board.decide("run-1", "B", new ApprovalResponse(ApprovalChoice.APPROVE, "alice", ""));

		PolicyDecision decision = result.get(10, TimeUnit.SECONDS);
		assertThat(decision.outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(decision.rule()).isEqualTo("audit-unavailable");
	}

	@Test
	void interruptedWaitDeniesAndKeepsTheInterruptFlag() throws Exception {
		AtomicBoolean flagKept = new AtomicBoolean();
		CompletableFuture<PolicyDecision> result = CompletableFuture.supplyAsync(() -> {
			PolicyDecision decision = approver(Duration.ofSeconds(30)).resolve("run-1", "B", WRITE, PENDING);
			flagKept.set(Thread.currentThread().isInterrupted());
			return decision;
		}, pool);
		awaitPending();
		pool.shutdownNow();

		assertThat(result.get(10, TimeUnit.SECONDS).outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(flagKept).isTrue();
		assertThat(board.pending()).isEmpty();
	}

	@Test
	void secondRequestForTheSameNodeIsDeniedNotQueued() throws Exception {
		board.request("run-1", "B", "already waiting", CLOCK.instant(), response -> {
		});

		PolicyDecision decision = approver(Duration.ofSeconds(30)).resolve("run-1", "B", WRITE, PENDING);

		assertThat(decision.outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(decision.rule()).isEqualTo("approval-unavailable");
	}

	@Test
	void decisionsThatDoNotNeedApprovalPassThroughUnchanged() {
		PolicyDecision allow = PolicyDecision.allow();

		assertThat(approver(Duration.ofSeconds(1)).resolve("run-1", "B", WRITE, allow)).isSameAs(allow);
		assertThat(board.pending()).isEmpty();
	}
}
