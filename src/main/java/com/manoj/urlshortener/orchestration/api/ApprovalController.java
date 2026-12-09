package com.manoj.urlshortener.orchestration.api;

import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;
import com.manoj.urlshortener.orchestration.approval.ApprovalResponse;
import com.manoj.urlshortener.orchestration.approval.PendingApproval;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * HTTP access to the {@link ApprovalBoard}: list what is waiting and record a decision.
 *
 * <p>If {@code orchestration.approvals.token} is set, every call must send the same value
 * in the {@code X-Approval-Token} header. This is a shared secret, not a login: it keeps
 * strangers out but does not say who is deciding, so {@code decidedBy} is still
 * self-reported. With no token configured the endpoints are open, which is only
 * acceptable for a local prototype.
 */
@RestController
public class ApprovalController {

	static final String TOKEN_HEADER = "X-Approval-Token";

	private final ApprovalBoard board;
	private final String token;

	public ApprovalController(ApprovalBoard board, @Value("${orchestration.approvals.token:}") String token) {
		this.board = board;
		this.token = token == null ? "" : token;
	}

	@GetMapping("/api/v1/approvals")
	public ResponseEntity<?> pending(@RequestHeader(value = TOKEN_HEADER, required = false) String presented) {
		if (!authorized(presented)) {
			return unauthorized();
		}
		List<PendingApproval> pending = board.pending();
		return ResponseEntity.ok(pending);
	}

	@PostMapping("/api/v1/approvals/{runId}/{nodeId}/decision")
	public ResponseEntity<?> decide(@PathVariable String runId, @PathVariable String nodeId,
			@RequestHeader(value = TOKEN_HEADER, required = false) String presented,
			@RequestBody ApprovalDecisionRequest request) {
		if (!authorized(presented)) {
			return unauthorized();
		}
		ApprovalResponse response = new ApprovalResponse(request.choice(), request.decidedBy(), request.comment());
		if (!board.decide(runId, nodeId, response)) {
			return problem(HttpStatus.NOT_FOUND, "Nothing is waiting for approval for that run and node");
		}
		return ResponseEntity.noContent().build();
	}

	@ExceptionHandler(IllegalArgumentException.class)
	public ResponseEntity<ProblemDetail> handleInvalidDecision(IllegalArgumentException ex) {
		return problem(HttpStatus.BAD_REQUEST, ex.getMessage());
	}

	private boolean authorized(String presented) {
		if (token.isEmpty()) {
			return true;
		}
		if (presented == null) {
			return false;
		}
		return MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
				presented.getBytes(StandardCharsets.UTF_8));
	}

	private static ResponseEntity<ProblemDetail> unauthorized() {
		return problem(HttpStatus.UNAUTHORIZED, "A valid " + TOKEN_HEADER + " header is required");
	}

	private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
		return ResponseEntity.of(ProblemDetail.forStatusAndDetail(status, detail)).build();
	}
}
