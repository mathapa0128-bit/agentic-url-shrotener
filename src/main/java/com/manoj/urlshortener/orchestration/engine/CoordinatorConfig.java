package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.audit.AuditSink;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;

/**
 * Everything a {@link WorkflowCoordinator} needs to run a workflow, besides the
 * {@link com.manoj.urlshortener.orchestration.model.WorkflowDefinition} itself: the agent
 * registry, per-node gates (a missing entry means "always pass"), the worker pool used to
 * run nodes concurrently, a {@link Sleeper} and {@link Clock} for the underlying
 * {@link NodeExecutor}s, a cooperative kill switch, and the circuit-breaker failure
 * threshold. The {@link AuditSink} is optional: when it is {@code null} the run is simply not
 * audited and the report carries no head hash.
 */
public record CoordinatorConfig(
		Map<String, Agent> agents,
		Map<String, EntryGate> entryGates,
		Map<String, ExitGate> exitGates,
		ExecutorService workers,
		Sleeper sleeper,
		Clock clock,
		BooleanSupplier killSwitch,
		int failureThreshold,
		AuditSink auditSink) {

	/** Creates a config without auditing. */
	public CoordinatorConfig(Map<String, Agent> agents, Map<String, EntryGate> entryGates,
			Map<String, ExitGate> exitGates, ExecutorService workers, Sleeper sleeper, Clock clock,
			BooleanSupplier killSwitch, int failureThreshold) {
		this(agents, entryGates, exitGates, workers, sleeper, clock, killSwitch, failureThreshold, null);
	}

	public CoordinatorConfig {
		Objects.requireNonNull(agents, "agents must not be null");
		Objects.requireNonNull(entryGates, "entryGates must not be null");
		Objects.requireNonNull(exitGates, "exitGates must not be null");
		Objects.requireNonNull(workers, "workers must not be null");
		Objects.requireNonNull(sleeper, "sleeper must not be null");
		Objects.requireNonNull(clock, "clock must not be null");
		Objects.requireNonNull(killSwitch, "killSwitch must not be null");
		if (failureThreshold < 1) {
			throw new IllegalArgumentException("failureThreshold must be >= 1, was " + failureThreshold);
		}
		agents = Map.copyOf(agents);
		entryGates = Map.copyOf(entryGates);
		exitGates = Map.copyOf(exitGates);
	}
}
