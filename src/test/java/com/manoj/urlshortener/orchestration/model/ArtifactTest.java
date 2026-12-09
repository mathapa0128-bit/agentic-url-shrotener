package com.manoj.urlshortener.orchestration.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArtifactTest {

    @Test
    void sameContentProducesSameHash() {
        Artifact first = Artifact.of("artifact-1", 1, "node-A", "hello world");
        Artifact second = Artifact.of("artifact-2", 1, "node-B", "hello world");

        assertThat(first.contentHash()).isEqualTo(second.contentHash());
    }

    @Test
    void differentContentProducesDifferentHash() {
        Artifact first = Artifact.of("artifact-1", 1, "node-A", "hello world");
        Artifact second = Artifact.of("artifact-1", 1, "node-A", "hello world!");

        assertThat(first.contentHash()).isNotEqualTo(second.contentHash());
    }

    @Test
    void hashIsLowercaseHexSha256() {
        Artifact artifact = Artifact.of("artifact-1", 1, "node-A", "hello world");

        assertThat(artifact.contentHash())
                .hasSize(64)
                .matches("[0-9a-f]+")
                .isEqualTo("b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9");
    }

    @Test
    void rejectsContentHashThatDoesNotMatchContent() {
        assertThatThrownBy(() -> new Artifact("artifact-1", 1, "deadbeef", "node-A", "hello world"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsVersionBelowOne() {
        assertThatThrownBy(() -> Artifact.of("artifact-1", 0, "node-A", "hello world"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNullContent() {
        assertThatThrownBy(() -> Artifact.of("artifact-1", 1, "node-A", null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
