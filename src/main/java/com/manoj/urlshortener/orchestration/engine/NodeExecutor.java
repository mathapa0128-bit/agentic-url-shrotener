package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.agent.AgentResult;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import com.manoj.urlshortener.orchestration.model.WorkflowRun;
import com.manoj.urlshortener.orchestration.workspace.WorkspaceConflictException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Drives a single {@link WorkflowNode} through its {@link NodeState} lifecycle: entry
 * gate, agent attempts with retry/backoff, fallback, and exit gate checks, recording
 * every attempt along the way. Only ever transitions the node it was asked to execute.
 */
public final class NodeExecutor {

    private final WorkflowRun run;
    private final Sleeper sleeper;
    private final BooleanSupplier stopRequested;
    private final Clock clock;
    private final AttemptScope scope;

    public NodeExecutor(WorkflowRun run, Sleeper sleeper, BooleanSupplier stopRequested, Clock clock) {
        this(run, sleeper, stopRequested, clock, null);
    }

    /** @param scope brackets each attempt (see {@link AttemptScope}); null means no side effects to manage */
    public NodeExecutor(WorkflowRun run, Sleeper sleeper, BooleanSupplier stopRequested, Clock clock,
                        AttemptScope scope) {
        this.run = Objects.requireNonNull(run, "run must not be null");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper must not be null");
        this.stopRequested = Objects.requireNonNull(stopRequested, "stopRequested must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.scope = scope;
    }

    public NodeOutcome execute(WorkflowNode node, AgentInput input, Agent primary, Agent fallback,
                               EntryGate entryGate, ExitGate exitGate) {
        Objects.requireNonNull(node, "node must not be null");
        Objects.requireNonNull(input, "input must not be null");
        Objects.requireNonNull(primary, "primary must not be null");
        Objects.requireNonNull(entryGate, "entryGate must not be null");
        Objects.requireNonNull(exitGate, "exitGate must not be null");

        String nodeId = node.id();
        NodeState currentState = run.state(nodeId);
        // A node a human approved arrives RUNNING: its entry gate was checked before approval was
        // requested, and the coordinator already moved it to RUNNING.
        boolean approved = currentState == NodeState.RUNNING;
        if (currentState != NodeState.READY && !approved) {
            throw new IllegalStateException(
                    "Node '" + nodeId + "' must be READY to execute, but was " + currentState);
        }

        List<AttemptRecord> attempts = new ArrayList<>();

        if (!approved) {
            if (stopRequested.getAsBoolean()) {
                run.transition(nodeId, NodeState.SAFE_STOPPED);
                return safeStopped(nodeId, attempts, "stop requested before start");
            }

            GateResult entryResult = checkEntryGate(entryGate, input);
            if (!entryResult.passed()) {
                run.transition(nodeId, NodeState.SKIPPED);
                return new NodeOutcome(nodeId, NodeOutcome.Status.SKIPPED, null, attempts, entryResult.reason());
            }

            run.transition(nodeId, NodeState.RUNNING);
        }

        int maxAttempts = node.retryPolicy().maxAttempts();
        Duration backoff = node.retryPolicy().backoff();
        String lastFailureReason = null;

        for (int attemptNumber = 1; attemptNumber <= maxAttempts; attemptNumber++) {
            if (attemptNumber > 1) {
                // Resuming after a backoff sleep: the node is still RETRYING here.
                if (stopRequested.getAsBoolean()) {
                    run.transition(nodeId, NodeState.SAFE_STOPPED);
                    return safeStopped(nodeId, attempts, "stop requested");
                }
                run.transition(nodeId, NodeState.RUNNING);
            } else if (stopRequested.getAsBoolean()) {
                run.transition(nodeId, NodeState.SAFE_STOPPED);
                return safeStopped(nodeId, attempts, "stop requested");
            }

            AttemptOutcome outcome = runAttempt(primary, input, exitGate, attemptNumber, false);
            attempts.add(outcome.record());

            if (outcome.succeeded()) {
                run.transition(nodeId, NodeState.SUCCEEDED);
                return new NodeOutcome(nodeId, NodeOutcome.Status.SUCCEEDED, outcome.result(), attempts,
                        "succeeded on attempt " + attemptNumber);
            }

            lastFailureReason = outcome.failureReason();

            boolean isLastAttempt = attemptNumber == maxAttempts;
            if (!isLastAttempt) {
                run.transition(nodeId, NodeState.RETRYING);
                try {
                    sleeper.sleep(backoff);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    run.transition(nodeId, NodeState.FAILED);
                    return new NodeOutcome(nodeId, NodeOutcome.Status.FAILED, null, attempts, "interrupted");
                }
            }
        }

        if (fallback != null) {
            run.transition(nodeId, NodeState.RETRYING);
            if (stopRequested.getAsBoolean()) {
                run.transition(nodeId, NodeState.SAFE_STOPPED);
                return safeStopped(nodeId, attempts, "stop requested");
            }
            run.transition(nodeId, NodeState.RUNNING);

            AttemptOutcome fallbackOutcome = runAttempt(fallback, input, exitGate, maxAttempts + 1, true);
            attempts.add(fallbackOutcome.record());

            if (fallbackOutcome.succeeded()) {
                run.transition(nodeId, NodeState.SUCCEEDED);
                return new NodeOutcome(nodeId, NodeOutcome.Status.SUCCEEDED, fallbackOutcome.result(), attempts,
                        "succeeded via fallback");
            }

            run.transition(nodeId, NodeState.FAILED);
            return new NodeOutcome(nodeId, NodeOutcome.Status.FAILED, null, attempts,
                    fallbackOutcome.failureReason());
        }

        run.transition(nodeId, NodeState.FAILED);
        return new NodeOutcome(nodeId, NodeOutcome.Status.FAILED, null, attempts, lastFailureReason);
    }

    private static NodeOutcome safeStopped(String nodeId, List<AttemptRecord> attempts, String reason) {
        return new NodeOutcome(nodeId, NodeOutcome.Status.SAFE_STOPPED, null, attempts, reason);
    }

    private AttemptOutcome runAttempt(Agent agent, AgentInput input, ExitGate exitGate, int attemptNumber,
                                      boolean usedFallback) {
        Instant startedAt = clock.instant();
        AgentResult result = null;
        String failureReason = null;
        boolean succeeded = false;
        try {
            if (scope != null) {
                scope.beginAttempt();
            }
            result = agent.execute(input);
            if (result == null) {
                failureReason = "agent returned no result";
            } else {
                GateResult exitResult = exitGate.check(result);
                if (exitResult.passed()) {
                    if (scope != null) {
                        scope.commit();
                    }
                    succeeded = true;
                } else {
                    failureReason = exitResult.reason();
                }
            }
        } catch (WorkspaceConflictException e) {
            failureReason = "workspace conflict: " + describeFailure(e);
        } catch (RuntimeException e) {
            failureReason = describeFailure(e);
        }
        Instant endedAt = clock.instant();

        AttemptRecord record = new AttemptRecord(attemptNumber, agent.name(), usedFallback, succeeded,
                succeeded ? null : failureReason, startedAt, endedAt);
        return new AttemptOutcome(record, succeeded, succeeded ? result : null, failureReason);
    }

    private static String describeFailure(RuntimeException e) {
        String message = e.getMessage();
        return message != null && !message.isBlank() ? message : e.getClass().getSimpleName();
    }

    static GateResult checkEntryGate(EntryGate entryGate, AgentInput input) {
        try {
            GateResult result = entryGate.check(input);
            return result != null ? result : GateResult.fail("entry gate returned no result");
        } catch (RuntimeException e) {
            return GateResult.fail("entry gate error: " + describeFailure(e));
        }
    }

    private record AttemptOutcome(AttemptRecord record, boolean succeeded, AgentResult result, String failureReason) {
    }
}
