package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.model.Artifact;
import com.manoj.urlshortener.orchestration.model.NodeState;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunReportTest {

    @Test
    void rejectsNullStatus() {
        assertThatThrownBy(() -> new RunReport(null, Map.of(), Map.of(), Map.of()))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void nullMapsBecomeEmpty() {
        RunReport report = new RunReport(RunStatus.SUCCEEDED, null, null, null);

        assertThat(report.finalStates()).isEmpty();
        assertThat(report.outcomes()).isEmpty();
        assertThat(report.artifacts()).isEmpty();
    }

    @Test
    void nodeMapsKeepTheOrderTheyWereGiven() {
        Map<String, NodeState> states = new LinkedHashMap<>();
        states.put("C", NodeState.SUCCEEDED);
        states.put("A", NodeState.SUCCEEDED);
        states.put("B", NodeState.SUCCEEDED);
        Map<String, NodeOutcome> outcomes = new LinkedHashMap<>();
        outcomes.put("C", outcome("C"));
        outcomes.put("A", outcome("A"));

        RunReport report = new RunReport(RunStatus.SUCCEEDED, states, outcomes, Map.of());

        assertThat(report.finalStates().keySet()).containsExactly("C", "A", "B");
        assertThat(report.outcomes().keySet()).containsExactly("C", "A");
    }

    @Test
    void artifactsAreSortedById() {
        Map<String, Artifact> artifacts = new LinkedHashMap<>();
        artifacts.put("z-art", Artifact.of("z-art", 1, "node", "z"));
        artifacts.put("a-art", Artifact.of("a-art", 1, "node", "a"));

        RunReport report = new RunReport(RunStatus.SUCCEEDED, Map.of(), Map.of(), artifacts);

        assertThat(report.artifacts().keySet()).containsExactly("a-art", "z-art");
    }

    @Test
    void mapsAreDefensivelyCopiedAndImmutable() {
        Map<String, NodeState> states = new LinkedHashMap<>();
        states.put("A", NodeState.SUCCEEDED);
        RunReport report = new RunReport(RunStatus.SUCCEEDED, states, Map.of(), Map.of());

        states.put("B", NodeState.FAILED);

        assertThat(report.finalStates()).containsOnlyKeys("A");
        assertThatThrownBy(() -> report.finalStates().put("X", NodeState.FAILED))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    private static NodeOutcome outcome(String nodeId) {
        return new NodeOutcome(nodeId, NodeOutcome.Status.SUCCEEDED, null, List.of(), "ok");
    }
}