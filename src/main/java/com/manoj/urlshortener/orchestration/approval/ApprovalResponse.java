package com.manoj.urlshortener.orchestration.approval;

/**
 * A human's decision. {@code decidedBy} is whatever the caller claims; the prototype has no
 * authentication, so it is recorded in the audit trail as self-reported. The comment is
 * length-limited because it is stored verbatim in the audit trail.
 */
public record ApprovalResponse(ApprovalChoice choice, String decidedBy, String comment) {

	public static final int MAX_COMMENT_LENGTH = 1000;
	public static final int MAX_NAME_LENGTH = 100;

	public ApprovalResponse {
		if (choice == null) {
			throw new IllegalArgumentException("choice must not be null");
		}
		if (decidedBy == null || decidedBy.isBlank() || decidedBy.length() > MAX_NAME_LENGTH) {
			throw new IllegalArgumentException("decidedBy must be 1 to " + MAX_NAME_LENGTH + " characters");
		}
		comment = comment == null ? "" : comment;
		if (comment.length() > MAX_COMMENT_LENGTH) {
			throw new IllegalArgumentException("comment must be at most " + MAX_COMMENT_LENGTH + " characters");
		}
	}
}
