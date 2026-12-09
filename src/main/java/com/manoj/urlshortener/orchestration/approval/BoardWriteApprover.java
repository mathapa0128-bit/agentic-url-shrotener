package com.manoj.urlshortener.orchestration.approval;

import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.AuditSink;
import com.manoj.urlshortener.orchestration.policy.ChangeRequest;
import com.manoj.urlshortener.orchestration.policy.PolicyDecision;
import com.manoj.urlshortener.orchestration.policy.PolicyOutcome;
import com.manoj.urlshortener.orchestration.policy.WriteApprover;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * Asks a human, through the {@link ApprovalBoard}, whether a policy-flagged change may be applied.
 *
 * <p>Unlike whole-node approval, this waits on the calling thread: the agent is in the middle of a
 * synchronous call and cannot continue without the answer, so the worker running it is held until
 * a human decides, the timeout passes, or a stop is requested (checked every 50 ms). The wait is
 * always bounded. Every outcome is audited as an {@code APPROVAL_DECISION}, and the result fails
 * closed: reject, requested changes, timeout, stop, interruption, an audit failure or any error
 * all mean DENY. Only an approval that was also recorded in the audit log means ALLOW.
 */
public final class BoardWriteApprover implements WriteApprover {

	private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
	private static final long LATE_DECISION_WAIT_SECONDS = 5;
	private static final int MAX_PATH_LENGTH = 200;
	private static final String SYSTEM = "system";

	private final ApprovalBoard board;
	private final Duration timeout;
	private final Clock clock;
	private final AuditSink auditSink;
	private final BooleanSupplier stopRequested;

	/** {@code auditSink} may be null, in which case decisions are not audited here. */
	public BoardWriteApprover(ApprovalBoard board, Duration timeout, Clock clock, AuditSink auditSink,
			BooleanSupplier stopRequested) {
		this.board = Objects.requireNonNull(board, "board must not be null");
		this.timeout = Objects.requireNonNull(timeout, "timeout must not be null");
		if (timeout.isZero() || timeout.isNegative()) {
			throw new IllegalArgumentException("timeout must be positive");
		}
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
		this.auditSink = auditSink;
		this.stopRequested = Objects.requireNonNull(stopRequested, "stopRequested must not be null");
	}

	@Override
	public PolicyDecision resolve(String runId, String nodeId, ChangeRequest request, PolicyDecision pending) {
		if (pending.outcome() != PolicyOutcome.REQUIRE_APPROVAL) {
			return pending;
		}
		String path = displayPath(request.path());
		CompletableFuture<ApprovalResponse> answer = new CompletableFuture<>();
		String reason = request.kind() + " " + path + " needs approval (" + pending.rule() + ": "
				+ pending.reason() + ")";
		try {
			board.request(runId, nodeId, reason, clock.instant(), answer::complete);
		}
		catch (RuntimeException e) {
			return PolicyDecision.deny("approval-unavailable", "could not ask for approval");
		}

		ApprovalResponse response = null;
		String ended = null;
		try {
			long deadline = System.nanoTime() + timeout.toNanos();
			while (response == null && ended == null) {
				long left = deadline - System.nanoTime();
				if (stopRequested.getAsBoolean()) {
					ended = "STOPPED";
				}
				else if (left <= 0) {
					ended = "TIMEOUT";
				}
				else {
					try {
						response = answer.get(Math.min(left, POLL_NANOS), TimeUnit.NANOSECONDS);
					}
					catch (TimeoutException keepWaiting) {
						// poll again
					}
				}
			}
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			ended = "INTERRUPTED";
		}
		catch (ExecutionException e) {
			ended = "ERROR";
		}

		if (response == null) {
			if (board.cancel(runId, nodeId)) {
				return endedWithoutAnswer(runId, nodeId, request, path, ended);
			}
			// A human decided in the instant we gave up; their answer is about to arrive.
			try {
				response = answer.get(LATE_DECISION_WAIT_SECONDS, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return PolicyDecision.deny("approval-unavailable", "interrupted while waiting for the decision");
			}
			catch (ExecutionException | TimeoutException e) {
				return PolicyDecision.deny("approval-unavailable", "the decision did not arrive");
			}
		}
		return applyResponse(runId, nodeId, request, path, response);
	}

	private PolicyDecision applyResponse(String runId, String nodeId, ChangeRequest request, String path,
			ApprovalResponse response) {
		Map<String, String> details = details(request, path, response.choice().name());
		details.put("comment", response.comment());
		if (!audit(runId, nodeId, response.decidedBy(), details)) {
			return PolicyDecision.deny("audit-unavailable", "the decision could not be written to the audit log");
		}
		String note = response.comment().isBlank() ? "" : ": " + response.comment();
		return switch (response.choice()) {
			case APPROVE -> new PolicyDecision(PolicyOutcome.ALLOW, "approval", "approved by " + response.decidedBy());
			case REJECT -> PolicyDecision.deny("approval-rejected", "rejected by " + response.decidedBy() + note);
			case REQUEST_CHANGES -> PolicyDecision.deny("approval-changes-requested",
					"changes requested by " + response.decidedBy() + note);
		};
	}

	private PolicyDecision endedWithoutAnswer(String runId, String nodeId, ChangeRequest request, String path,
			String ended) {
		String why = ended == null ? "ERROR" : ended;
		audit(runId, nodeId, SYSTEM, details(request, path, why));
		return PolicyDecision.deny("approval-" + why.toLowerCase(java.util.Locale.ROOT),
				"no approval was given (" + why.toLowerCase(java.util.Locale.ROOT) + ")");
	}

	private Map<String, String> details(ChangeRequest request, String path, String decision) {
		Map<String, String> details = new LinkedHashMap<>();
		details.put("scope", "change");
		details.put("kind", request.kind().name());
		details.put("path", path);
		details.put("decision", decision);
		return details;
	}

	private boolean audit(String runId, String nodeId, String actor, Map<String, String> details) {
		if (auditSink == null) {
			return true;
		}
		try {
			auditSink.record(runId, nodeId, AuditEventType.APPROVAL_DECISION, actor, details);
			return true;
		}
		catch (RuntimeException e) {
			return false;
		}
	}

	/** The path comes from an agent, so it is shortened and stripped of control characters before a human reads it. */
	private static String displayPath(String path) {
		if (path == null) {
			return "'(none)'";
		}
		StringBuilder clean = new StringBuilder();
		for (int i = 0; i < path.length() && clean.length() < MAX_PATH_LENGTH; i++) {
			char c = path.charAt(i);
			clean.append(Character.isISOControl(c) ? '?' : c);
		}
		if (path.length() > MAX_PATH_LENGTH) {
			clean.append("...");
		}
		return "'" + clean + "'";
	}
}
