package com.manoj.urlshortener.orchestration.scenarios;

import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;
import com.manoj.urlshortener.orchestration.approval.ApprovalChoice;
import com.manoj.urlshortener.orchestration.approval.ApprovalResponse;
import com.manoj.urlshortener.orchestration.approval.PendingApproval;

import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

/**
 * Answers approval requests from a script so a scenario can run without a person. It is a stand-in
 * for the human and says so: every decision is made by a name starting with {@code scripted-}, so
 * the audit trail can never be mistaken for a real review.
 */
public final class ApprovalAutopilot implements AutoCloseable {

	/** The name recorded as the decider. */
	public static final String NAME = "scripted-reviewer";

	private static final long POLL_NANOS = 5_000_000L;

	private final ApprovalBoard board;
	private final Function<PendingApproval, ApprovalResponse> script;
	private final Thread thread;

	public ApprovalAutopilot(ApprovalBoard board, Function<PendingApproval, ApprovalResponse> script) {
		this.board = Objects.requireNonNull(board, "board must not be null");
		this.script = Objects.requireNonNull(script, "script must not be null");
		this.thread = new Thread(this::loop, "approval-autopilot");
		this.thread.setDaemon(true);
		this.thread.start();
	}

	/** A script that approves everything. */
	public static Function<PendingApproval, ApprovalResponse> approveAll() {
		return pending -> new ApprovalResponse(ApprovalChoice.APPROVE, NAME, "scripted approval for the demo");
	}

	private void loop() {
		while (!Thread.currentThread().isInterrupted()) {
			for (PendingApproval pending : board.pending()) {
				board.decide(pending.runId(), pending.nodeId(), script.apply(pending));
			}
			LockSupport.parkNanos(POLL_NANOS);
		}
	}

	@Override
	public void close() {
		thread.interrupt();
		try {
			thread.join(2_000);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
