package com.manoj.urlshortener.orchestration.model;

import com.manoj.urlshortener.orchestration.agent.AgentResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentResultTest {

    @Test
    void rejectsNullOrBlankRationale() {
        assertThatThrownBy(() -> new AgentResult(List.of(), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AgentResult(List.of(), " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nullOutputsBecomeEmptyList() {
        assertThat(new AgentResult(null, "did nothing").outputs()).isEmpty();
    }

    @Test
    void outputsAreDefensivelyCopiedAndImmutable() {
        List<Artifact> mutable = new ArrayList<>();
        mutable.add(Artifact.of("a1", 1, "node-A", "content"));
        AgentResult result = new AgentResult(mutable, "produced one artifact");

        mutable.clear();

        assertThat(result.outputs()).hasSize(1);
        assertThatThrownBy(() -> result.outputs().clear()).isInstanceOf(UnsupportedOperationException.class);
    }
}