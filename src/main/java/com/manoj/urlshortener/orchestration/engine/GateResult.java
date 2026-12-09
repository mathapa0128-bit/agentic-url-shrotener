package com.manoj.urlshortener.orchestration.engine;

/**
 * The outcome of an entry or exit gate check: whether it passed, and if not, why.
 */
public record GateResult(boolean passed, String reason) {

	public GateResult {
		if (!passed && (reason == null || reason.isBlank())) {
			throw new IllegalArgumentException("reason must not be blank when the gate fails");
		}
	}

	public static GateResult pass() {
		return new GateResult(true, null);
	}

	public static GateResult fail(String reason) {
		return new GateResult(false, reason);
	}
}
