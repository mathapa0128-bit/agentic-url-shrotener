package com.manoj.urlshortener.orchestration.model;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowNodeTest {

	private static final RetryPolicy DEFAULT_RETRY = new RetryPolicy(1, Duration.ZERO);

	@Test
	void treatsNullDependsOnAsEmptySet() {
		WorkflowNode node = new WorkflowNode("A", "agent-A", null, false, DEFAULT_RETRY, null);

		assertThat(node.dependsOn()).isEmpty();
	}

	@Test
	void dependsOnIsDefensivelyCopiedAndImmutable() {
		Set<String> mutable = new HashSet<>(Set.of("B"));
		WorkflowNode node = new WorkflowNode("A", "agent-A", mutable, false, DEFAULT_RETRY, null);
		mutable.add("C");

		assertThat(node.dependsOn()).containsExactly("B");
		assertThatThrownBy(() -> node.dependsOn().add("D")).isInstanceOf(UnsupportedOperationException.class);
	}

	@Test
	void rejectsBlankId() {
		assertThatThrownBy(() -> new WorkflowNode(" ", "agent-A", Set.of(), false, DEFAULT_RETRY, null))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void rejectsBlankAgentName() {
		assertThatThrownBy(() -> new WorkflowNode("A", " ", Set.of(), false, DEFAULT_RETRY, null))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void rejectsNullRetryPolicy() {
		assertThatThrownBy(() -> new WorkflowNode("A", "agent-A", Set.of(), false, null, null))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void allowsNullFallbackAgentName() {
		WorkflowNode node = new WorkflowNode("A", "agent-A", Set.of(), false, DEFAULT_RETRY, null);

		assertThat(node.fallbackAgentName()).isNull();
	}
}
