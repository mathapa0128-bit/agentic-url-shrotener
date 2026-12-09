package com.manoj.urlshortener.orchestration.model;

/**
 * Thrown when a {@link WorkflowDefinition} fails structural validation: duplicate node
 * ids, dependencies on unknown nodes, or cycles in the dependency graph.
 */
public class InvalidWorkflowException extends RuntimeException {

	public InvalidWorkflowException(String message) {
		super(message);
	}
}
