package com.manoj.urlshortener.orchestration.audit;

/**
 * The result of verifying an audit event chain: either fully valid, or invalid with the
 * sequence number at which the first problem was found and a human-readable reason.
 */
public record VerificationResult(boolean valid, Long firstBadSequence, String reason) {

	public VerificationResult {
		if (valid && (firstBadSequence != null || reason != null)) {
			throw new IllegalArgumentException("a valid result must not carry firstBadSequence or reason");
		}
		if (!valid && firstBadSequence == null) {
			throw new IllegalArgumentException("an invalid result must report firstBadSequence");
		}
		if (!valid && (reason == null || reason.isBlank())) {
			throw new IllegalArgumentException("an invalid result must explain why");
		}
	}

	public static VerificationResult ok() {
		return new VerificationResult(true, null, null);
	}

	public static VerificationResult invalid(long firstBadSequence, String reason) {
		return new VerificationResult(false, firstBadSequence, reason);
	}
}
