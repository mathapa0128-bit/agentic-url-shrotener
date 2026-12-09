package com.manoj.urlshortener.orchestration.scenarios;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A clock that moves forward by a fixed step every time it is read. A scenario run reads the clock in
 * a fixed order, so the timestamps, durations and hashes in its saved audit trail are the same every
 * time, yet the durations are not all zero.
 */
public final class StepClock extends Clock {

	private final Instant start;
	private final Duration step;
	private final AtomicLong reads = new AtomicLong();

	public StepClock(Instant start, Duration step) {
		this.start = Objects.requireNonNull(start, "start must not be null");
		this.step = Objects.requireNonNull(step, "step must not be null");
		if (step.isNegative() || step.isZero()) {
			throw new IllegalArgumentException("step must be positive");
		}
	}

	@Override
	public ZoneId getZone() {
		return ZoneOffset.UTC;
	}

	@Override
	public Clock withZone(ZoneId zone) {
		return this;
	}

	@Override
	public Instant instant() {
		return start.plus(step.multipliedBy(reads.getAndIncrement()));
	}
}
