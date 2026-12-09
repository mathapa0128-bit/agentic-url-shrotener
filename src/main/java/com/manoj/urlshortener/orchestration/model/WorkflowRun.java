package com.manoj.urlshortener.orchestration.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Tracks the live {@link NodeState} of every node in a {@link WorkflowDefinition} as a
 * workflow executes. All reads and writes are synchronized so this class can be shared
 * safely across the threads driving different nodes of the same run.
 */
public final class WorkflowRun {

	/**
	 * Told about every applied state change. It runs while the run's lock is held, so the
	 * order of calls always matches the order of state changes; it must be fast and must
	 * not call back into this run.
	 */
	@FunctionalInterface
	public interface TransitionListener {
		void onTransition(String nodeId, NodeState from, NodeState to);
	}

	private final WorkflowDefinition definition;
	private final Map<String, NodeState> states;
	private TransitionListener listener = (nodeId, from, to) -> {
	};

	public WorkflowRun(WorkflowDefinition definition) {
		if (definition == null) {
			throw new IllegalArgumentException("definition must not be null");
		}
		this.definition = definition;
		this.states = new LinkedHashMap<>();
		for (String nodeId : definition.topologicalOrder()) {
			this.states.put(nodeId, NodeState.PENDING);
		}
	}

	public synchronized void setTransitionListener(TransitionListener listener) {
		if (listener == null) {
			throw new IllegalArgumentException("listener must not be null");
		}
		this.listener = listener;
	}

	public synchronized NodeState state(String nodeId) {
		return requireState(nodeId);
	}

	/**
	 * Attempts to move {@code nodeId} from its current state to {@code to}. Validates the
	 * transition with {@link NodeStateMachine#requireAllowed(NodeState, NodeState)} before
	 * applying it; if the transition is illegal, the node's state is left unchanged and the
	 * listener is not called. After a legal change the {@link TransitionListener} is called
	 * under the lock; if it throws, the change stays applied and the exception propagates.
	 *
	 * @return the node's state prior to this call
	 */
	public synchronized NodeState transition(String nodeId, NodeState to) {
		NodeState previous = requireState(nodeId);
		NodeStateMachine.requireAllowed(previous, to);
		states.put(nodeId, to);
		listener.onTransition(nodeId, previous, to);
		return previous;
	}

	/**
	 * Ids of nodes that are {@code PENDING} and whose direct predecessors have all
	 * {@code SUCCEEDED}, in the workflow's topological order. This is a read-only query;
	 * use {@link #claimReadyNodes()} to dispatch work.
	 */
	public synchronized List<String> readyNodes() {
		List<String> ready = new ArrayList<>();
		for (String nodeId : definition.topologicalOrder()) {
			if (states.get(nodeId) != NodeState.PENDING) {
				continue;
			}
			boolean allPredecessorsSucceeded = definition.predecessors(nodeId).stream()
					.allMatch(predecessorId -> states.get(predecessorId) == NodeState.SUCCEEDED);
			if (allPredecessorsSucceeded) {
				ready.add(nodeId);
			}
		}
		return ready;
	}

	/**
	 * Atomically finds every ready node and moves it to {@code READY}, returning the ids
	 * this call claimed. Concurrent callers receive disjoint sets, so each node is
	 * dispatched exactly once.
	 */
	public synchronized List<String> claimReadyNodes() {
		return claimReadyNodes(nodeId -> true);
	}

	/**
	 * Like {@link #claimReadyNodes()}, but only claims ready nodes the caller says are
	 * eligible; the others stay {@code PENDING} and are offered again on the next call.
	 */
	public synchronized List<String> claimReadyNodes(Predicate<String> eligible) {
		List<String> claimed = new ArrayList<>();
		for (String nodeId : readyNodes()) {
			if (eligible.test(nodeId)) {
				transition(nodeId, NodeState.READY);
				claimed.add(nodeId);
			}
		}
		return claimed;
	}

	/**
	 * Atomically moves the node to {@code SKIPPED} if (and only if) it is still
	 * {@code PENDING}.
	 *
	 * @return true if this call skipped it
	 */
	public synchronized boolean skipIfPending(String nodeId) {
		if (requireState(nodeId) != NodeState.PENDING) {
			return false;
		}
		transition(nodeId, NodeState.SKIPPED);
		return true;
	}

	public synchronized Map<String, NodeState> snapshot() {
		return Collections.unmodifiableMap(new LinkedHashMap<>(states));
	}

	public synchronized boolean isComplete() {
		return states.values().stream().allMatch(state -> state == NodeState.SUCCEEDED || state == NodeState.SKIPPED);
	}

	private NodeState requireState(String nodeId) {
		NodeState state = states.get(nodeId);
		if (state == null) {
			throw new IllegalArgumentException("Unknown node id: " + nodeId);
		}
		return state;
	}
}