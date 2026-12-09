package com.manoj.urlshortener.orchestration.model;

import com.manoj.urlshortener.orchestration.agent.AgentInput;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentInputTest {

    @Test
    void rejectsBlankNodeId() {
        assertThatThrownBy(() -> new AgentInput(" ", Map.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nullInputsBecomeEmptyMap() {
        assertThat(new AgentInput("A", null).inputs()).isEmpty();
    }

    @Test
    void inputsAreDefensivelyCopiedAndImmutable() {
        Map<String, Artifact> mutable = new HashMap<>();
        mutable.put("a1", Artifact.of("a1", 1, "node-X", "content"));
        AgentInput input = new AgentInput("A", mutable);

        mutable.clear();

        assertThat(input.inputs()).containsKey("a1");
        assertThatThrownBy(() -> input.inputs().clear()).isInstanceOf(UnsupportedOperationException.class);
    }
}