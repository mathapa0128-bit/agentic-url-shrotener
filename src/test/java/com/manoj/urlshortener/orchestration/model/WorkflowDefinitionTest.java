package com.manoj.urlshortener.orchestration.model;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowDefinitionTest {

    private static final RetryPolicy DEFAULT_RETRY = new RetryPolicy(1, Duration.ZERO);

    private static WorkflowNode node(String id, String... dependsOn) {
        return new WorkflowNode(id, "agent-" + id, Set.of(dependsOn), false, DEFAULT_RETRY, null);
    }

    @Test
    void detectsCycles() {
        WorkflowNode a = node("A", "B");
        WorkflowNode b = node("B", "A");

        assertThatThrownBy(() -> new WorkflowDefinition(List.of(a, b)))
                .isInstanceOf(InvalidWorkflowException.class)
                .hasMessageContaining("cycle");
    }

    @Test
    void rejectsMissingDependency() {
        WorkflowNode a = node("A", "missing");

        assertThatThrownBy(() -> new WorkflowDefinition(List.of(a)))
                .isInstanceOf(InvalidWorkflowException.class)
                .hasMessageContaining("missing");
    }

    @Test
    void rejectsDuplicateIds() {
        WorkflowNode a1 = node("A");
        WorkflowNode a2 = node("A");

        assertThatThrownBy(() -> new WorkflowDefinition(List.of(a1, a2)))
                .isInstanceOf(InvalidWorkflowException.class)
                .hasMessageContaining("Duplicate")
                .hasMessageContaining("A");
    }

    @Test
    void producesTopologicalOrderForDiamondGraph() {
        WorkflowNode a = node("A");
        WorkflowNode b = node("B", "A");
        WorkflowNode c = node("C", "A");
        WorkflowNode d = node("D", "B", "C");

        WorkflowDefinition definition = new WorkflowDefinition(List.of(d, c, b, a));

        List<String> order = definition.topologicalOrder();

        assertThat(order).containsExactlyInAnyOrder("A", "B", "C", "D");
        assertThat(order.indexOf("A")).isLessThan(order.indexOf("B"));
        assertThat(order.indexOf("A")).isLessThan(order.indexOf("C"));
        assertThat(order.indexOf("B")).isLessThan(order.indexOf("D"));
        assertThat(order.indexOf("C")).isLessThan(order.indexOf("D"));
    }

    @Test
    void predecessorsAndSuccessorsReflectDirectEdgesOnly() {
        WorkflowNode a = node("A");
        WorkflowNode b = node("B", "A");
        WorkflowNode c = node("C", "A");
        WorkflowNode d = node("D", "B", "C");
        WorkflowDefinition definition = new WorkflowDefinition(List.of(a, b, c, d));

        assertThat(definition.predecessors("D")).containsExactlyInAnyOrder("B", "C");
        assertThat(definition.successors("A")).containsExactlyInAnyOrder("B", "C");
        assertThat(definition.predecessors("A")).isEmpty();
        assertThat(definition.successors("D")).isEmpty();
    }

    @Test
    void predecessorsThrowsForUnknownNodeId() {
        WorkflowDefinition definition = new WorkflowDefinition(List.of(node("A")));

        assertThatThrownBy(() -> definition.predecessors("missing"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsSelfDependency() {
        assertThatThrownBy(() -> new WorkflowDefinition(List.of(node("A", "A"))))
                .isInstanceOf(InvalidWorkflowException.class)
                .hasMessageContaining("cycle");
    }

    @Test
    void detectsCycleInsideLargerGraph() {
        WorkflowNode a = node("A");
        WorkflowNode b = node("B", "A", "D");
        WorkflowNode c = node("C", "B");
        WorkflowNode d = node("D", "C");

        assertThatThrownBy(() -> new WorkflowDefinition(List.of(a, b, c, d)))
                .isInstanceOf(InvalidWorkflowException.class)
                .hasMessageContaining("cycle");
    }

    @Test
    void topologicalOrderIsDeterministicRegardlessOfInputOrder() {
        WorkflowNode a = node("A");
        WorkflowNode b = node("B", "A");
        WorkflowNode c = node("C", "A");
        WorkflowNode d = node("D", "B", "C");

        WorkflowDefinition definition = new WorkflowDefinition(List.of(d, c, b, a));

        assertThat(definition.topologicalOrder()).containsExactly("A", "B", "C", "D");
    }

    @Test
    void exposedCollectionsAreImmutable() {
        WorkflowDefinition definition = new WorkflowDefinition(List.of(node("A"), node("B", "A")));

        assertThatThrownBy(() -> definition.topologicalOrder().add("X"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> definition.successors("A").add("X"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
