package com.manoj.urlshortener.orchestration.engine;

import java.time.Duration;

/**
 * Abstraction over blocking for a retry backoff, so {@link NodeExecutor} can be unit
 * tested without any real sleeping.
 */
@FunctionalInterface
public interface Sleeper {

	void sleep(Duration duration) throws InterruptedException;
}
