package com.manoj.urlshortener.orchestration.model;

/**
 * Thrown when a transition between two {@link NodeState}s is not permitted by the
 * {@link NodeStateMachine}.
 */
public class IllegalStateTransitionException extends RuntimeException {

	private final NodeState from;
	private final NodeState to;

	public IllegalStateTransitionException(NodeState from, NodeState to) {
		super("Illegal node state transition from " + from + " to " + to);
		this.from = from;
		this.to = to;
	}

	public NodeState from() {
		return from;
	}

	public NodeState to() {
		return to;
	}
}
