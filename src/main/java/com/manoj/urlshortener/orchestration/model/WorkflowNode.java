package com.manoj.urlshortener.orchestration.model;

import java.util.Set;

/**
 * A single step in a workflow: the agent it runs, which other nodes it depends on,
 * whether it requires human approval before executing, its retry behavior, and an
 * optional fallback agent to invoke if all retries are exhausted.
 */
public record WorkflowNode(
        String id,
        String agentName,
        Set<String> dependsOn,
        boolean requiresApproval,
        RetryPolicy retryPolicy,
        String fallbackAgentName) {

    public WorkflowNode {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        if (agentName == null || agentName.isBlank()) {
            throw new IllegalArgumentException("agentName must not be blank");
        }
        if (retryPolicy == null) {
            throw new IllegalArgumentException("retryPolicy must not be null");
        }
        dependsOn = dependsOn == null
                ? Set.of()
                : Set.copyOf(dependsOn);
    }
}
