package com.manoj.urlshortener.orchestration.model;

import java.util.*;

/**
 * Defines which {@link NodeState} transitions are legal for a workflow node and lets
 * callers query or enforce that table. This class has no state of its own beyond the
 * fixed transition table and cannot be instantiated.
 */
public final class NodeStateMachine {

    private static final Map<NodeState, Set<NodeState>> TRANSITIONS = buildTransitions();

    private NodeStateMachine() {
        throw new UnsupportedOperationException("NodeStateMachine is a utility class and cannot be instantiated");
    }

    private static Map<NodeState, Set<NodeState>> buildTransitions() {
        Map<NodeState, Set<NodeState>> transitions = new EnumMap<>(NodeState.class);
        transitions.put(NodeState.PENDING,
                EnumSet.of(NodeState.READY, NodeState.SKIPPED, NodeState.SAFE_STOPPED));
        transitions.put(NodeState.READY,
                EnumSet.of(NodeState.RUNNING, NodeState.AWAITING_APPROVAL, NodeState.SKIPPED, NodeState.SAFE_STOPPED));
        transitions.put(NodeState.AWAITING_APPROVAL,
                EnumSet.of(NodeState.RUNNING, NodeState.FAILED, NodeState.PENDING, NodeState.SAFE_STOPPED));
        transitions.put(NodeState.RUNNING,
                EnumSet.of(NodeState.SUCCEEDED, NodeState.FAILED, NodeState.RETRYING, NodeState.SAFE_STOPPED));
        transitions.put(NodeState.RETRYING,
                EnumSet.of(NodeState.RUNNING, NodeState.FAILED, NodeState.SAFE_STOPPED));
        transitions.put(NodeState.FAILED,
                EnumSet.of(NodeState.ROLLED_BACK, NodeState.SAFE_STOPPED));
        transitions.put(NodeState.SUCCEEDED,
                EnumSet.of(NodeState.PENDING, NodeState.ROLLED_BACK));
        transitions.put(NodeState.ROLLED_BACK,
                EnumSet.of(NodeState.PENDING));
        transitions.put(NodeState.SKIPPED,
                EnumSet.of(NodeState.PENDING));
        transitions.put(NodeState.SAFE_STOPPED,
                EnumSet.noneOf(NodeState.class));

        Map<NodeState, Set<NodeState>> immutable = new EnumMap<>(NodeState.class);
        transitions.forEach((state, targets) -> immutable.put(state, Collections.unmodifiableSet(targets)));
        return Collections.unmodifiableMap(immutable);
    }

    public static boolean isAllowed(NodeState from, NodeState to) {
        Objects.requireNonNull(from, "from must not be null");
        Objects.requireNonNull(to, "to must not be null");
        return TRANSITIONS.get(from).contains(to);
    }

    public static Set<NodeState> allowedFrom(NodeState from) {
        Objects.requireNonNull(from, "from must not be null");
        return TRANSITIONS.get(from);
    }

    public static boolean isTerminal(NodeState state) {
        Objects.requireNonNull(state, "state must not be null");
        return TRANSITIONS.get(state).isEmpty();
    }

    public static void requireAllowed(NodeState from, NodeState to) {
        if (!isAllowed(from, to)) {
            throw new IllegalStateTransitionException(from, to);
        }
    }

}
