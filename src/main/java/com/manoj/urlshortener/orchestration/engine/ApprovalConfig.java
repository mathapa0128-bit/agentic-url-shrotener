package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;

import java.time.Duration;
import java.util.Objects;

/**
 * How nodes that {@code requiresApproval} are handled: the board humans decide on, how long a node
 * may wait before it fails, and how many times a human may ask for changes before the node fails.
 */
public record ApprovalConfig(ApprovalBoard board, Duration timeout, int maxChangeRequests) {

	public ApprovalConfig {
		Objects.requireNonNull(board, "board must not be null");
		Objects.requireNonNull(timeout, "timeout must not be null");
		if (timeout.isZero() || timeout.isNegative()) {
			throw new IllegalArgumentException("timeout must be positive");
		}
		if (maxChangeRequests < 0) {
			throw new IllegalArgumentException("maxChangeRequests must be >= 0, was " + maxChangeRequests);
		}
	}
}
