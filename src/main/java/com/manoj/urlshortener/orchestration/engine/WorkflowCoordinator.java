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
import com.manoj.urlshortener.orchestration.replan.ArtifactUpdateBoard;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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

    /** What the coordinator's loop waits for: a node finishing, a human deciding, or a changed input. */
    private sealed interface LoopEvent permits NodeDone, Decided, Wake {
    }

    /** An updated artifact was submitted; the loop should look at the update board. */
    private record Wake() implements LoopEvent {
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
        Map<String, Artifact> initial = initialArtifacts == null ? new HashMap<>() : new HashMap<>(initialArtifacts);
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

        Map<String, Map<String, String>> consumed = new HashMap<>();
        ApprovalFlow flow = new ApprovalFlow(run, initial, outcomes, artifacts, consecutiveFailures,
                breakerTripped, stopRequested, completed, audit, consumed);
        ReplanFlow replans = new ReplanFlow(run, initial, outcomes, artifacts, flow, stopRequested, completed,
                audit, consumed);
        replans.bind();

        int inFlight = 0;
        try {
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
                            AgentInput input = flow.inputFor(nodeId);
                            consumed.put(nodeId, hashesOf(input));
                            dispatch(run, node, input, outcomes, artifacts, consecutiveFailures,
                                    breakerTripped, stopRequested, completed, audit);
                        }
                    }
                }
                if (inFlight == 0) {
                    if (replans.closeIfIdle()) {
                        break;
                    }
                    inFlight -= replans.drain();
                    continue;
                }
                LoopEvent event = flow.isWaiting() ? pollUninterruptibly(completed, APPROVAL_POLL_NANOS)
                        : takeUninterruptibly(completed);
                if (event instanceof NodeDone done) {
                    inFlight--;
                    replans.onNodeDone(done.outcome().nodeId());
                }
                else if (event instanceof Decided decided) {
                    inFlight -= flow.onDecision(decided.nodeId(), decided.response());
                }
                else if (event instanceof Wake) {
                    inFlight -= replans.drain();
                }
            }
        }
        finally {
            replans.unbind();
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
        private final Map<String, Map<String, String>> consumed;

        ApprovalFlow(WorkflowRun run, Map<String, Artifact> initial, Map<String, NodeOutcome> outcomes,
                     Map<String, Artifact> artifacts, AtomicInteger consecutiveFailures, AtomicBoolean breakerTripped,
                     BooleanSupplier stopRequested, BlockingQueue<LoopEvent> completed, RunAudit audit,
                     Map<String, Map<String, String>> consumed) {
            this.consumed = consumed;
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
                    AgentInput fresh = inputFor(nodeId);
                    consumed.put(nodeId, hashesOf(fresh));
                    dispatch(run, definition.node(nodeId).orElseThrow(), fresh, outcomes, artifacts,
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

        /**
         * A changed input makes every waiting approval stale, so each node still waiting is withdrawn and
         * goes back to PENDING to ask again. A node a human decided at the same moment stays as it is.
         *
         * @return the ids moved back to PENDING (each one leaves the loop's in-flight count)
         */
        List<String> resetWaiting() {
            List<String> reset = new ArrayList<>();
            for (String nodeId : List.copyOf(awaiting.keySet())) {
                if (withdraw(nodeId)) {
                    run.transition(nodeId, NodeState.PENDING);
                    reset.add(nodeId);
                }
            }
            return reset;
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

    /** The content hash of every artifact in the input, by id: what a node actually consumed. */
    private static Map<String, String> hashesOf(AgentInput input) {
        Map<String, String> hashes = new HashMap<>();
        input.inputs().forEach((id, artifact) -> hashes.put(id, artifact.contentHash()));
        return hashes;
    }

    /**
     * Re-planning for one run, used only from the coordinator's own thread. A changed input artifact
     * (see {@link ArtifactUpdateBoard}) is acted on like this: nodes that already succeeded used the old
     * version, so they go back to PENDING and run again; a node still running cannot be interrupted, so
     * its result is discarded when it finishes; a node waiting for approval is asked again. Nodes do not
     * declare which artifacts they read, so every node that has run counts as a consumer.
     */
    private final class ReplanFlow {

        private final WorkflowRun run;
        private final Map<String, Artifact> initial;
        private final Map<String, NodeOutcome> outcomes;
        private final Map<String, Artifact> artifacts;
        private final ApprovalFlow approvals;
        private final BooleanSupplier stopRequested;
        private final BlockingQueue<LoopEvent> completed;
        private final RunAudit audit;
        private final Map<String, Map<String, String>> consumed;
        private final Set<String> staleRunning = new HashSet<>();
        private int applied = 0;

        ReplanFlow(WorkflowRun run, Map<String, Artifact> initial, Map<String, NodeOutcome> outcomes,
                   Map<String, Artifact> artifacts, ApprovalFlow approvals, BooleanSupplier stopRequested,
                   BlockingQueue<LoopEvent> completed, RunAudit audit, Map<String, Map<String, String>> consumed) {
            this.run = run;
            this.initial = initial;
            this.outcomes = outcomes;
            this.artifacts = artifacts;
            this.approvals = approvals;
            this.stopRequested = stopRequested;
            this.completed = completed;
            this.audit = audit;
            this.consumed = consumed;
        }

        void bind() {
            if (config.replan() != null) {
                config.replan().board().bind(audit.runId(), () -> completed.add(new Wake()));
            }
        }

        void unbind() {
            if (config.replan() != null) {
                config.replan().board().unbind(audit.runId());
            }
        }

        /** True if the run may finish: nothing was left on the update board. */
        boolean closeIfIdle() {
            return config.replan() == null || config.replan().board().closeIfEmpty(audit.runId());
        }

        /** Acts on every submitted update. @return how many nodes left the loop's in-flight count */
        int drain() {
            if (config.replan() == null) {
                return 0;
            }
            int removed = 0;
            for (Artifact update : config.replan().board().drain(audit.runId())) {
                removed += apply(update);
            }
            return removed;
        }

        /** A node that was running on an outdated input and succeeded anyway is thrown back. */
        void onNodeDone(String nodeId) {
            if (staleRunning.remove(nodeId) && run.state(nodeId) == NodeState.SUCCEEDED) {
                resetNode(nodeId);
                Map<String, String> details = new LinkedHashMap<>();
                details.put("outcome", "RESET_AFTER_RUN");
                details.put("node", nodeId);
                audit.record(nodeId, AuditEventType.REPLAN, COORDINATOR_ACTOR, details);
            }
        }

        private int apply(Artifact update) {
            Map<String, String> details = new LinkedHashMap<>();
            details.put("artifact", update.id());
            details.put("version", Integer.toString(update.version()));
            details.put("newHash", update.contentHash());
            String refusal = refusal(update);
            if (refusal != null) {
                details.put("outcome", "REFUSED");
                details.put("reason", refusal);
                audit.record(null, AuditEventType.REPLAN, COORDINATOR_ACTOR, details);
                return 0;
            }
            Artifact previous = initial.get(update.id());
            if (previous != null) {
                details.put("oldHash", previous.contentHash());
            }
            initial.put(update.id(), update);
            artifacts.put(update.id(), update);
            applied++;

            List<String> reset = new ArrayList<>();
            List<String> stale = new ArrayList<>();
            for (String nodeId : definition.topologicalOrder()) {
                NodeState state = run.state(nodeId);
                if (state == NodeState.SUCCEEDED && consumed.containsKey(nodeId)) {
                    resetNode(nodeId);
                    reset.add(nodeId);
                }
                else if (state == NodeState.RUNNING && consumed.containsKey(nodeId)) {
                    staleRunning.add(nodeId);
                    stale.add(nodeId);
                }
            }
            List<String> asked = approvals.resetWaiting();
            details.put("outcome", "APPLIED");
            details.put("replan", Integer.toString(applied));
            details.put("reset", String.join(",", reset));
            details.put("runningWillBeDiscarded", String.join(",", stale));
            details.put("approvalsReasked", String.join(",", asked));
            audit.record(null, AuditEventType.REPLAN, COORDINATOR_ACTOR, details);
            return asked.size();
        }

        /** Why this update must not be acted on, or null if it may be. */
        private String refusal(Artifact update) {
            if (stopRequested.getAsBoolean()) {
                return "the run is stopping";
            }
            if (definition.node(update.producedByNodeId()).isPresent()
                    || (artifacts.containsKey(update.id()) && !initial.containsKey(update.id()))) {
                return "that artifact is produced by a node, so re-run the node instead";
            }
            Artifact previous = initial.get(update.id());
            if (previous != null && previous.contentHash().equals(update.contentHash())) {
                return "content unchanged";
            }
            if (previous != null && update.version() <= previous.version()) {
                return "version must be higher than " + previous.version();
            }
            if (applied >= config.replan().maxReplans()) {
                return "re-plan limit of " + config.replan().maxReplans() + " reached";
            }
            return null;
        }

        /** Forgets a finished node's result so it runs again from the current inputs. */
        private void resetNode(String nodeId) {
            NodeOutcome old = outcomes.remove(nodeId);
            if (old != null && old.result() != null) {
                for (Artifact output : old.result().outputs()) {
                    artifacts.remove(output.id(), output);
                }
            }
            consumed.remove(nodeId);
            run.transition(nodeId, NodeState.PENDING);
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