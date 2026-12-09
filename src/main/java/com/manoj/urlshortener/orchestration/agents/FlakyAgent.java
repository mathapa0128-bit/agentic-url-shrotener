package com.manoj.urlshortener.orchestration.agents;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Wraps an agent so its first {@code failures} calls fail, then lets it work. Used to show retries,
 * fallbacks and rollback on purpose and repeatably. The failure message is fixed text, never input.
 */
public final class FlakyAgent implements Agent {

	private final Agent delegate;
	private final int failures;
	private final AtomicInteger calls = new AtomicInteger();

	public FlakyAgent(Agent delegate, int failures) {
		this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
		if (failures < 0) {
			throw new IllegalArgumentException("failures must be >= 0, was " + failures);
		}
		this.failures = failures;
	}

	@Override
	public AgentResult execute(AgentInput input) {
		int call = calls.incrementAndGet();
		if (call <= failures) {
			throw new IllegalStateException("injected failure " + call + " of " + failures);
		}
		return delegate.execute(input);
	}

	@Override
	public String name() {
		return delegate.name();
	}

	/** How many times this agent has been called, failures included. */
	public int calls() {
		return calls.get();
	}
}
