package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.AuditSink;
import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.NodeStateMachine;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import com.manoj.urlshortener.orchestration.model.WorkflowRun;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * Drives an entire {@link WorkflowDefinition} to completion by repeatedly claiming ready
 * nodes and dispatching one {@link NodeExecutor} per node to {@link CoordinatorConfig#workers()}.
 * Honors a cooperative kill switch and a consecutive-failure circuit breaker, cascades
 * {@code SKIPPED} to every pending descendant of a failed or skipped node, and reports a
 * single aggregate {@link RunReport} at the end. The coordinator never shuts down the
 * worker pool; the caller owns its lifecycle.
 */
public final class WorkflowCoordinator {

    private static final EntryGate ALWAYS_PASS_ENTRY = input -> GateResult.pass();
    private static final ExitGate ALWAYS_PASS_EXIT = result -> GateResult.pass();

    private static final Pattern RUN_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final String ENGINE_ACTOR = "engine";
    private static final String COORDINATOR_ACTOR = "coordinator";

    private final WorkflowDefinition definition;
    private final CoordinatorConfig config;

    public WorkflowCoordinator(WorkflowDefinition definition, CoordinatorConfig config) {
        this.definition = Objects.requireNonNull(definition, "definition must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        for (String nodeId : definition.topologicalOrder()) {
            WorkflowNode node = definition.node(nodeId).orElseThrow();
            requireKnownAgent(node.id(), node.agentName());
            if (node.fallbackAgentName() != null) {
                requireKnownAgent(node.id(), node.fallbackAgentName());
            }
        }
    }

    private void requireKnownAgent(String nodeId, String agentName) {
        if (!config.agents().containsKey(agentName)) {
            throw new IllegalArgumentException(
                    "Node '" + nodeId + "' references unknown agent '" + agentName + "'");
        }
    }

    public RunReport run(Map<String, Artifact> initialArtifacts) {
        return run(UUID.randomUUID().toString(), initialArtifacts);
    }

    /**
     * Runs the workflow under the given run id, which names the audit trail. The id must
     * match {@code [A-Za-z0-9_-]{1,64}} because it becomes part of an export file name.
     */
    public RunReport run(String runId, Map<String, Artifact> initialArtifacts) {
        if (runId == null || !RUN_ID_PATTERN.matcher(runId).matches()) {
            throw new IllegalArgumentException("runId must match [A-Za-z0-9_-]{1,64}, was " + runId);
        }
        Map<String, Artifact> initial = initialArtifacts == null ? Map.of() : Map.copyOf(initialArtifacts);
        WorkflowRun run = new WorkflowRun(definition);
        Map<String, NodeOutcome> outcomes = new ConcurrentHashMap<>();
        Map<String, Artifact> artifacts = new ConcurrentHashMap<>(initial);
        BlockingQueue<NodeOutcome> completed = new LinkedBlockingQueue<>();

        AtomicInteger consecutiveFailures = new AtomicInteger(0);
        AtomicBoolean breakerTripped = new AtomicBoolean(false);
        BooleanSupplier stopRequested = () -> config.killSwitch().getAsBoolean() || breakerTripped.get();

        RunAudit audit = new RunAudit(config.auditSink(), runId, breakerTripped);
        audit.record(null, AuditEventType.RUN_STARTED, COORDINATOR_ACTOR,
                Map.of("nodes", Integer.toString(definition.topologicalOrder().size()),
                        "initialArtifacts", String.join(",", new TreeSet<>(initial.keySet()))));
        run.setTransitionListener((nodeId, from, to) -> audit.record(nodeId, AuditEventType.NODE_TRANSITION,
                ENGINE_ACTOR, Map.of("from", from.name(), "to", to.name())));

        int inFlight = 0;
        while (true) {
            if (!stopRequested.getAsBoolean()) {
                for (String nodeId : run.claimReadyNodes(id -> predecessorsRecorded(id, outcomes))) {
                    inFlight++;
                    dispatch(run, nodeId, initial, outcomes, artifacts, consecutiveFailures, breakerTripped,
                            stopRequested, completed, audit);
                }
            }
            if (inFlight == 0) {
                break;
            }
            takeUninterruptibly(completed);
            inFlight--;
        }

        if (stopRequested.getAsBoolean()) {
            for (String nodeId : definition.topologicalOrder()) {
                if (run.state(nodeId) == NodeState.PENDING) {
                    run.transition(nodeId, NodeState.SAFE_STOPPED);
                }
            }
        }

        Map<String, NodeOutcome> orderedOutcomes = new LinkedHashMap<>();
        for (String nodeId : definition.topologicalOrder()) {
            NodeOutcome outcome = outcomes.get(nodeId);
            if (outcome != null) {
                orderedOutcomes.put(nodeId, outcome);
            }
        }

        RunStatus status = computeStatus(run);
        audit.record(null, AuditEventType.RUN_FINISHED, COORDINATOR_ACTOR, Map.of("status", status.name()));
        return new RunReport(status, run.snapshot(), orderedOutcomes, artifacts, audit.enabled() ? runId : null,
                audit.headHashOrNull());
    }

    /**
     * A node's state becomes SUCCEEDED slightly before its worker stores its outcome. A
     * successor must not be claimed in that gap, or it would be handed incomplete inputs.
     */
    private boolean predecessorsRecorded(String nodeId, Map<String, NodeOutcome> outcomes) {
        return definition.predecessors(nodeId).stream().allMatch(outcomes::containsKey);
    }

    /**
     * Builds the node's {@link AgentInput} from the already-known predecessor outputs and
     * submits its task to {@link CoordinatorConfig#workers()}. If the pool refuses the task,
     * the node never started, so it is moved to SAFE_STOPPED, the breaker is tripped and
     * completion is signalled here; nothing else would ever report on it.
     */
    private void dispatch(WorkflowRun run, String nodeId, Map<String, Artifact> initial,
                          Map<String, NodeOutcome> outcomes, Map<String, Artifact> artifacts,
                          AtomicInteger consecutiveFailures, AtomicBoolean breakerTripped, BooleanSupplier stopRequested,
                          BlockingQueue<NodeOutcome> completed, RunAudit audit) {
        WorkflowNode node = definition.node(nodeId).orElseThrow();

        Map<String, Artifact> inputs = new LinkedHashMap<>(initial);
        for (String predecessorId : definition.predecessors(nodeId)) {
            NodeOutcome predecessorOutcome = outcomes.get(predecessorId);
            if (predecessorOutcome != null && predecessorOutcome.result() != null) {
                for (Artifact artifact : predecessorOutcome.result().outputs()) {
                    inputs.put(artifact.id(), artifact);
                }
            }
        }
        AgentInput input = new AgentInput(nodeId, inputs);

        try {
            config.workers().execute(() -> runOnWorker(run, node, input, outcomes, artifacts,
                    consecutiveFailures, breakerTripped, stopRequested, completed, audit));
        }
        catch (RejectedExecutionException e) {
            breakerTripped.set(true);
            run.transition(nodeId, NodeState.SAFE_STOPPED);
            NodeOutcome rejected = new NodeOutcome(nodeId, NodeOutcome.Status.SAFE_STOPPED, null, List.of(),
                    "worker pool rejected the task");
            outcomes.put(nodeId, rejected);
            completed.add(rejected);
        }
    }

    /**
     * Runs one node on a worker thread and immediately applies the resulting bookkeeping
     * (failure counting, circuit breaker, cascade-skip) before signalling completion, so a
     * constrained pool observes a tripped breaker before it starts the next queued node.
     * Completion is always signalled. A JVM {@link Error} marks the node FAILED, is
     * signalled like any other failure, and is then rethrown rather than swallowed.
     */
    private void runOnWorker(WorkflowRun run, WorkflowNode node, AgentInput input,
                             Map<String, NodeOutcome> outcomes, Map<String, Artifact> artifacts,
                             AtomicInteger consecutiveFailures, AtomicBoolean breakerTripped, BooleanSupplier stopRequested,
                             BlockingQueue<NodeOutcome> completed, RunAudit audit) {
        String nodeId = node.id();
        NodeOutcome outcome;
        Error fatal = null;
        try {
            outcome = runNode(run, node, input, stopRequested, audit.runId());
        }
        catch (Error e) {
            fatal = e;
            outcome = failNode(run, nodeId, "worker error: " + e.getClass().getSimpleName());
        }
        rollBackIfFailed(run, outcome);
        try {
            recordOutcome(run, outcome, outcomes, artifacts, consecutiveFailures, breakerTripped, audit);
        }
        finally {
            completed.add(outcome);
        }
        if (fatal != null) {
            throw fatal;
        }
    }

    private NodeOutcome runNode(WorkflowRun run, WorkflowNode node, AgentInput input, BooleanSupplier stopRequested,
                                String runId) {
        String nodeId = node.id();
        try {
            Agent primary = config.agents().get(node.agentName());
            Agent fallback = node.fallbackAgentName() == null ? null : config.agents().get(node.fallbackAgentName());
            EntryGate entryGate = config.entryGates().getOrDefault(nodeId, ALWAYS_PASS_ENTRY);
            ExitGate exitGate = config.exitGates().getOrDefault(nodeId, ALWAYS_PASS_EXIT);
            NodeWorkspaceSession session = null;
            AgentInput effectiveInput = input;
            if (config.workspace() != null) {
                session = new NodeWorkspaceSession(config.workspace(), config.policyEngine(), runId, nodeId);
                effectiveInput = input.withWorkspace(session.agentWorkspace());
            }
            NodeExecutor executor = new NodeExecutor(run, config.sleeper(), stopRequested, config.clock(), session);
            return executor.execute(node, effectiveInput, primary, fallback, entryGate, exitGate);
        }
        catch (RuntimeException e) {
            return failNode(run, nodeId, "executor error: " + describeFailure(e));
        }
    }

    /**
     * A node's task failed outside the normal attempt/retry machinery (for example a broken
     * clock, or a JVM error). Moves the node to {@code FAILED} if that transition is legal
     * from its current state, otherwise to {@code SAFE_STOPPED}, and always reports a
     * {@code FAILED} outcome so it counts toward the circuit breaker.
     */
    private NodeOutcome failNode(WorkflowRun run, String nodeId, String reason) {
        NodeState current = run.state(nodeId);
        if (NodeStateMachine.isAllowed(current, NodeState.FAILED)) {
            run.transition(nodeId, NodeState.FAILED);
        }
        else if (NodeStateMachine.isAllowed(current, NodeState.SAFE_STOPPED)) {
            run.transition(nodeId, NodeState.SAFE_STOPPED);
        }
        return new NodeOutcome(nodeId, NodeOutcome.Status.FAILED, null, List.of(), reason);
    }

    /**
     * A failed node's staged workspace changes were never published, so rolling it back means
     * recording that fact: FAILED becomes ROLLED_BACK. Only done when the run has a workspace.
     */
    private void rollBackIfFailed(WorkflowRun run, NodeOutcome outcome) {
        if (config.workspace() != null && outcome.status() == NodeOutcome.Status.FAILED
                && run.state(outcome.nodeId()) == NodeState.FAILED) {
            run.transition(outcome.nodeId(), NodeState.ROLLED_BACK);
        }
    }

    private static String describeFailure(RuntimeException e) {
        String message = e.getMessage();
        return message != null && !message.isBlank() ? message : e.getClass().getSimpleName();
    }

    private void recordOutcome(WorkflowRun run, NodeOutcome outcome, Map<String, NodeOutcome> outcomes,
                               Map<String, Artifact> artifacts, AtomicInteger consecutiveFailures, AtomicBoolean breakerTripped,
                               RunAudit audit) {
        outcomes.put(outcome.nodeId(), outcome);
        Map<String, String> details = new LinkedHashMap<>();
        details.put("status", outcome.status().name());
        details.put("attempts", Integer.toString(outcome.attempts().size()));
        if (outcome.reason() != null) {
            details.put("reason", outcome.reason());
        }
        audit.record(outcome.nodeId(), AuditEventType.NODE_OUTCOME, ENGINE_ACTOR, details);
        switch (outcome.status()) {
            case SUCCEEDED -> {
                consecutiveFailures.set(0);
                if (outcome.result() != null) {
                    for (Artifact artifact : outcome.result().outputs()) {
                        artifacts.put(artifact.id(), artifact);
                    }
                }
            }
            case FAILED -> {
                if (consecutiveFailures.incrementAndGet() >= config.failureThreshold()) {
                    breakerTripped.set(true);
                }
                cascadeSkip(run, outcome.nodeId());
            }
            case SKIPPED -> cascadeSkip(run, outcome.nodeId());
            case SAFE_STOPPED -> {
                // A stop was already in effect; nothing further to react to.
            }
        }
    }

    /**
     * Moves every transitive descendant of {@code nodeId} that is still {@code PENDING} to
     * {@code SKIPPED}. {@link WorkflowRun#skipIfPending} is atomic, so two failing branches
     * that share a descendant cannot both try to skip it.
     */
    private void cascadeSkip(WorkflowRun run, String nodeId) {
        for (String successorId : definition.successors(nodeId)) {
            if (run.skipIfPending(successorId)) {
                cascadeSkip(run, successorId);
            }
        }
    }

    /**
     * Derived from the final node states, so it describes what actually happened: any
     * stopped node gives SAFE_STOPPED, else any failure gives FAILED, else SUCCEEDED only
     * if every node succeeded, else INCOMPLETE.
     */
    private static RunStatus computeStatus(WorkflowRun run) {
        Map<String, NodeState> states = run.snapshot();
        if (states.containsValue(NodeState.SAFE_STOPPED)) {
            return RunStatus.SAFE_STOPPED;
        }
        if (states.containsValue(NodeState.FAILED) || states.containsValue(NodeState.ROLLED_BACK)) {
            return RunStatus.FAILED;
        }
        if (states.values().stream().allMatch(state -> state == NodeState.SUCCEEDED)) {
            return RunStatus.SUCCEEDED;
        }
        return RunStatus.INCOMPLETE;
    }

    /**
     * Records audit events for one run. If the sink throws, the failure is remembered, the
     * circuit breaker is tripped so no further work starts without an audit trail, and the
     * exception is swallowed: it must never escape into {@link WorkflowRun}'s lock or a
     * worker, where it could leave a node claimed but never dispatched. A run whose audit
     * failed reports no head hash, which marks its trail as incomplete.
     */
    private static final class RunAudit {

        private final AuditSink sink;
        private final String runId;
        private final AtomicBoolean breakerTripped;
        private final AtomicBoolean failed = new AtomicBoolean(false);

        RunAudit(AuditSink sink, String runId, AtomicBoolean breakerTripped) {
            this.sink = sink;
            this.runId = runId;
            this.breakerTripped = breakerTripped;
        }

        String runId() {
            return runId;
        }

        boolean enabled() {
            return sink != null;
        }

        void record(String nodeId, AuditEventType type, String actor, Map<String, String> details) {
            if (sink == null || failed.get()) {
                return;
            }
            try {
                sink.record(runId, nodeId, type, actor, details);
            }
            catch (RuntimeException e) {
                failed.set(true);
                breakerTripped.set(true);
            }
        }

        String headHashOrNull() {
            if (sink == null || failed.get()) {
                return null;
            }
            try {
                return sink.headHash(runId);
            }
            catch (RuntimeException e) {
                return null;
            }
        }
    }

    /**
     * Blocks for the next completed outcome, retrying if this thread is interrupted while
     * waiting (the kill switch is the cooperative cancellation mechanism; the coordinator
     * thread itself is not meant to be interrupted). Restores the interrupt flag so callers
     * can still observe it after {@link #run} returns.
     */
    private static NodeOutcome takeUninterruptibly(BlockingQueue<NodeOutcome> queue) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return queue.take();
                }
                catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}