package com.manoj.urlshortener.orchestration.model;

import java.time.Duration;

/**
 * Retry behavior for a workflow node: how many attempts are allowed and how long to
 * back off between attempts.
 */
public record RetryPolicy(int maxAttempts, Duration backoff) {

	public RetryPolicy {
		if (maxAttempts < 1) {
			throw new IllegalArgumentException("maxAttempts must be >= 1, was " + maxAttempts);
		}
		if (backoff == null) {
			throw new IllegalArgumentException("backoff must not be null");
		}
		if (backoff.isNegative()) {
			throw new IllegalArgumentException("backoff must not be negative");
		}
	}
}
