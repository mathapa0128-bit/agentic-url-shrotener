package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.agent.AgentResult;

/**
 * Checked after a node's agent produces a result; a failing result is treated as a
 * failed attempt, eligible for retry or fallback just like a thrown exception.
 */
@FunctionalInterface
public interface ExitGate {

	GateResult check(AgentResult result);
}
