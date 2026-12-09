package com.manoj.urlshortener.orchestration.agent;

/**
 * An executable unit of work in a workflow: given {@link AgentInput}, produces an
 * {@link AgentResult}. Implementations are expected to be stateless and safe to invoke
 * concurrently for different nodes.
 */
public interface Agent {

	AgentResult execute(AgentInput input);

	String name();
}
