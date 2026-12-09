package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.Agent;
import com.manoj.urlshortener.orchestration.agent.AgentInput;
import com.manoj.urlshortener.orchestration.approval.ApprovalResponse;
import com.manoj.urlshortener.orchestration.approval.BoardWriteApprover;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.AuditSink;
import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.model.NodeState;
import com.manoj.urlshortener.orchestration.model.NodeStateMachine;
import com.manoj.urlshortener.orchestration.model.WorkflowDefinition;
import com.manoj.urlshortener.orchestration.model.WorkflowNode;
import com.manoj.urlshortener.orchestration.model.WorkflowRun;
import com.manoj.urlshortener.orchestration.policy.WriteApprover;

import java.util.HashMap;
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
import java.util.concurrent.TimeUnit;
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
    private static final long APPROVAL_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    /** What the coordinator's loop waits for: a node finishing, or a human deciding. */
    private sealed interface LoopEvent permits NodeDone, Decided {
    }

    private record NodeDone(NodeOutcome outcome) implements LoopEvent {
    }

    private record Decided(String nodeId, ApprovalResponse response) implements LoopEvent {
    }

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
            if (node.requiresApproval() && config.approvals() == null) {
                throw new IllegalArgumentException(
                        "Node '" + node.id() + "' requires approval but no ApprovalConfig was given");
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
        BlockingQueue<LoopEvent> completed = new LinkedBlockingQueue<>();

        AtomicInteger consecutiveFailures = new AtomicInteger(0);
        AtomicBoolean breakerTripped = new AtomicBoolean(false);
        BooleanSupplier stopRequested = () -> config.killSwitch().getAsBoolean() || breakerTripped.get();

        RunAudit audit = new RunAudit(config.auditSink(), runId, breakerTripped);
        audit.record(null, AuditEventType.RUN_STARTED, COORDINATOR_ACTOR,
                Map.of("nodes", Integer.toString(definition.topologicalOrder().size()),
                        "initialArtifacts", String.join(",", new TreeSet<>(initial.keySet()))));
        run.setTransitionListener((nodeId, from, to) -> audit.record(nodeId, AuditEventType.NODE_TRANSITION,
                ENGINE_ACTOR, Map.of("from", from.name(), "to", to.name())));

        ApprovalFlow flow = new ApprovalFlow(run, initial, outcomes, artifacts, consecutiveFailures,
                breakerTripped, stopRequested, completed, audit);

        int inFlight = 0;
        while (true) {
            inFlight -= flow.sweepTimeouts();
            if (stopRequested.getAsBoolean()) {
                inFlight -= flow.stopAll();
            }
            else {
                for (String nodeId : run.claimReadyNodes(id -> predecessorsRecorded(id, outcomes))) {
                    inFlight++;
                    WorkflowNode node = definition.node(nodeId).orElseThrow();
                    if (node.requiresApproval()) {
                        if (!flow.request(node)) {
                            inFlight--;
                        }
                    }
                    else {
                        dispatch(run, node, flow.inputFor(nodeId), outcomes, artifacts, consecutiveFailures,
                                breakerTripped, stopRequested, completed, audit);
                    }
                }
            }
            if (inFlight == 0) {
                break;
            }
            LoopEvent event = flow.isWaiting() ? pollUninterruptibly(completed, APPROVAL_POLL_NANOS)
                    : takeUninterruptibly(completed);
            if (event instanceof NodeDone) {
                inFlight--;
            }
            else if (event instanceof Decided decided) {
                inFlight -= flow.onDecision(decided.nodeId(), decided.response());
            }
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
     * The node's {@link AgentInput}: the initial artifacts, the outputs of its finished
     * predecessors, and the human feedback artifact if changes were requested.
     */
    private AgentInput buildInput(String nodeId, Map<String, Artifact> initial, Map<String, NodeOutcome> outcomes,
                                  Artifact feedback) {
        Map<String, Artifact> inputs = new LinkedHashMap<>(initial);
        for (String predecessorId : definition.predecessors(nodeId)) {
            NodeOutcome predecessorOutcome = outcomes.get(predecessorId);
            if (predecessorOutcome != null && predecessorOutcome.result() != null) {
                for (Artifact artifact : predecessorOutcome.result().outputs()) {
                    inputs.put(artifact.id(), artifact);
                }
            }
        }
        if (feedback != null) {
            inputs.put(feedback.id(), feedback);
        }
        return new AgentInput(nodeId, inputs);
    }

    /**
     * Submits the node's task to {@link CoordinatorConfig#workers()}. If the pool refuses the
     * task, the node never started, so it is moved to SAFE_STOPPED, the breaker is tripped and
     * completion is signalled here; nothing else would ever report on it.
     */
    private void dispatch(WorkflowRun run, WorkflowNode node, AgentInput input,
                          Map<String, NodeOutcome> outcomes, Map<String, Artifact> artifacts,
                          AtomicInteger consecutiveFailures, AtomicBoolean breakerTripped, BooleanSupplier stopRequested,
                          BlockingQueue<LoopEvent> completed, RunAudit audit) {
        String nodeId = node.id();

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
            completed.add(new NodeDone(rejected));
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
                             BlockingQueue<LoopEvent> completed, RunAudit audit) {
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
            recordOutcome(run, outcome, outcomes, artifacts, consecutiveFailures, breakerTripped, audit, true);
        }
        finally {
            completed.add(new NodeDone(outcome));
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
                WriteApprover approver = config.approvals() == null ? null
                        : new BoardWriteApprover(config.approvals().board(), config.approvals().timeout(),
                                config.clock(), config.auditSink(), stopRequested);
                session = new NodeWorkspaceSession(config.workspace(), config.policyEngine(), approver, runId,
                        nodeId);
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
                               RunAudit audit, boolean countsTowardBreaker) {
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
                if (countsTowardBreaker && consecutiveFailures.incrementAndGet() >= config.failureThreshold()) {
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
     * Approval handling for one run. Used only from the coordinator's own thread, so its maps need
     * no locking. A node waiting here holds no thread: it is registered on the
     * {@link com.manoj.urlshortener.orchestration.approval.ApprovalBoard}, and the decision, a
     * timeout or a safe-stop later reaches it through the coordinator loop. Every method returns
     * how many nodes it removed from the loop's in-flight count.
     */
    private final class ApprovalFlow {

        private record Awaiting(AgentInput input, long deadlineNanos) {
        }

        private final WorkflowRun run;
        private final Map<String, Artifact> initial;
        private final Map<String, NodeOutcome> outcomes;
        private final Map<String, Artifact> artifacts;
        private final AtomicInteger consecutiveFailures;
        private final AtomicBoolean breakerTripped;
        private final BooleanSupplier stopRequested;
        private final BlockingQueue<LoopEvent> completed;
        private final RunAudit audit;
        private final Map<String, Awaiting> awaiting = new LinkedHashMap<>();
        private final Map<String, Integer> changeRequests = new HashMap<>();
        private final Map<String, Artifact> feedback = new HashMap<>();

        ApprovalFlow(WorkflowRun run, Map<String, Artifact> initial, Map<String, NodeOutcome> outcomes,
                     Map<String, Artifact> artifacts, AtomicInteger consecutiveFailures, AtomicBoolean breakerTripped,
                     BooleanSupplier stopRequested, BlockingQueue<LoopEvent> completed, RunAudit audit) {
            this.run = run;
            this.initial = initial;
            this.outcomes = outcomes;
            this.artifacts = artifacts;
            this.consecutiveFailures = consecutiveFailures;
            this.breakerTripped = breakerTripped;
            this.stopRequested = stopRequested;
            this.completed = completed;
            this.audit = audit;
        }

        boolean isWaiting() {
            return !awaiting.isEmpty();
        }

        AgentInput inputFor(String nodeId) {
            return buildInput(nodeId, initial, outcomes, feedback.get(nodeId));
        }

        /**
         * Moves a just-claimed node to AWAITING_APPROVAL and registers it on the board. The entry
         * gate is checked first, so a node that would be skipped anyway never asks a human.
         *
         * @return true if the node is now waiting (still in flight), false if it finished here
         */
        boolean request(WorkflowNode node) {
            String nodeId = node.id();
            AgentInput input = inputFor(nodeId);
            EntryGate entryGate = config.entryGates().getOrDefault(nodeId, ALWAYS_PASS_ENTRY);
            GateResult gate = NodeExecutor.checkEntryGate(entryGate, input);
            if (!gate.passed()) {
                run.transition(nodeId, NodeState.SKIPPED);
                finish(new NodeOutcome(nodeId, NodeOutcome.Status.SKIPPED, null, List.of(), gate.reason()));
                return false;
            }
            run.transition(nodeId, NodeState.AWAITING_APPROVAL);
            ApprovalConfig approvals = config.approvals();
            try {
                approvals.board().request(audit.runId(), nodeId, "node '" + nodeId + "' needs human approval before it runs",
                        config.clock().instant(), response -> completed.add(new Decided(nodeId, response)));
            }
            catch (RuntimeException e) {
                run.transition(nodeId, NodeState.FAILED);
                finish(new NodeOutcome(nodeId, NodeOutcome.Status.FAILED, null, List.of(),
                        "could not request approval: " + describeFailure(e)));
                return false;
            }
            awaiting.put(nodeId, new Awaiting(input, System.nanoTime() + approvals.timeout().toNanos()));
            return true;
        }

        /** Handles a human decision that arrived through the loop. */
        int onDecision(String nodeId, ApprovalResponse response) {
            Awaiting waiting = awaiting.remove(nodeId);
            if (waiting == null) {
                return 0;
            }
            audit.record(nodeId, AuditEventType.APPROVAL_DECISION, response.decidedBy(),
                    Map.of("decision", response.choice().name(), "comment", response.comment()));
            String who = response.decidedBy() + (response.comment().isBlank() ? "" : ": " + response.comment());
            switch (response.choice()) {
                case APPROVE -> {
                    if (stopRequested.getAsBoolean()) {
                        run.transition(nodeId, NodeState.SAFE_STOPPED);
                        finish(new NodeOutcome(nodeId, NodeOutcome.Status.SAFE_STOPPED, null, List.of(),
                                "stop requested after approval"));
                        return 1;
                    }
                    run.transition(nodeId, NodeState.RUNNING);
                    dispatch(run, definition.node(nodeId).orElseThrow(), waiting.input(), outcomes, artifacts,
                            consecutiveFailures, breakerTripped, stopRequested, completed, audit);
                    return 0;
                }
                case REJECT -> {
                    run.transition(nodeId, NodeState.FAILED);
                    finish(new NodeOutcome(nodeId, NodeOutcome.Status.FAILED, null, List.of(),
                            "rejected by " + who
                                    + (response.comment().isBlank() ? "" : ": " + response.comment())));
                    return 1;
                }
                case REQUEST_CHANGES -> {
                    int count = changeRequests.merge(nodeId, 1, Integer::sum);
                    if (count > config.approvals().maxChangeRequests()) {
                        run.transition(nodeId, NodeState.FAILED);
                        finish(new NodeOutcome(nodeId, NodeOutcome.Status.FAILED, null, List.of(),
                                "changes requested " + count + " times, the limit is "
                                        + config.approvals().maxChangeRequests() + "; last by " + who));
                        return 1;
                    }
                    feedback.put(nodeId, Artifact.of("feedback-" + nodeId, count, "approver",
                            response.comment().isBlank() ? "changes requested" : response.comment()));
                    run.transition(nodeId, NodeState.PENDING);
                    return 1;
                }
            }
            return 0;
        }

        /** Fails every waiting node whose deadline passed and that nobody decided first. */
        int sweepTimeouts() {
            if (awaiting.isEmpty()) {
                return 0;
            }
            long now = System.nanoTime();
            int removed = 0;
            for (String nodeId : List.copyOf(awaiting.keySet())) {
                if (now - awaiting.get(nodeId).deadlineNanos() >= 0 && withdraw(nodeId)) {
                    audit.record(nodeId, AuditEventType.APPROVAL_DECISION, "system",
                            Map.of("decision", "TIMEOUT", "comment", ""));
                    run.transition(nodeId, NodeState.FAILED);
                    finish(new NodeOutcome(nodeId, NodeOutcome.Status.FAILED, null, List.of(),
                            "approval timed out after " + config.approvals().timeout()));
                    removed++;
                }
            }
            return removed;
        }

        /** Safe-stops every waiting node that nobody decided first. */
        int stopAll() {
            int removed = 0;
            for (String nodeId : List.copyOf(awaiting.keySet())) {
                if (withdraw(nodeId)) {
                    run.transition(nodeId, NodeState.SAFE_STOPPED);
                    finish(new NodeOutcome(nodeId, NodeOutcome.Status.SAFE_STOPPED, null, List.of(),
                            "stop requested while awaiting approval"));
                    removed++;
                }
            }
            return removed;
        }

        /** True if the node was still waiting on the board, so this thread owns its outcome. */
        private boolean withdraw(String nodeId) {
            if (!config.approvals().board().cancel(audit.runId(), nodeId)) {
                return false;
            }
            awaiting.remove(nodeId);
            return true;
        }

        /** Records an outcome decided here. A human or timer decision is not an agent failure, so it never counts toward the breaker. */
        private void finish(NodeOutcome outcome) {
            recordOutcome(run, outcome, outcomes, artifacts, consecutiveFailures, breakerTripped, audit, false);
        }
    }

    /**
     * Blocks for the next completed outcome, retrying if this thread is interrupted while
     * waiting (the kill switch is the cooperative cancellation mechanism; the coordinator
     * thread itself is not meant to be interrupted). Restores the interrupt flag so callers
     * can still observe it after {@link #run} returns.
     */
    private static LoopEvent takeUninterruptibly(BlockingQueue<LoopEvent> queue) {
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

    /** Like {@link #takeUninterruptibly} but gives up after {@code nanos}, returning null. */
    private static LoopEvent pollUninterruptibly(BlockingQueue<LoopEvent> queue, long nanos) {
        boolean interrupted = false;
        try {
            long deadline = System.nanoTime() + nanos;
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return null;
                }
                try {
                    return queue.poll(remaining, TimeUnit.NANOSECONDS);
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