package com.manoj.urlshortener.orchestration.engine;

/**
 * Brackets each agent attempt of a node so its side effects can be undone or published as a
 * unit. {@link #beginAttempt} runs before every attempt (including the fallback) and discards
 * whatever an earlier attempt left behind; {@link #commit} runs once, only after an attempt
 * succeeded and passed the exit gate. If it throws, the attempt counts as failed.
 */
public interface AttemptScope {

	void beginAttempt();

	void commit();
}
