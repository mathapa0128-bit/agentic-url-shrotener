package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.AgentInput;

/**
 * Checked before a node's agent runs; a failing result skips the node without invoking
 * its agent.
 */
@FunctionalInterface
public interface EntryGate {

	GateResult check(AgentInput input);
}
