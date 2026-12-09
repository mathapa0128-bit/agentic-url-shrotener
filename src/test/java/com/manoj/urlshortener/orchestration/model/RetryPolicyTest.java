package com.manoj.urlshortener.orchestration.model;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetryPolicyTest {

	@Test
	void acceptsValidMaxAttempts() {
		RetryPolicy policy = new RetryPolicy(3, Duration.ofSeconds(1));

		assertThat(policy.maxAttempts()).isEqualTo(3);
		assertThat(policy.backoff()).isEqualTo(Duration.ofSeconds(1));
	}

	@Test
	void rejectsMaxAttemptsBelowOne() {
		assertThatThrownBy(() -> new RetryPolicy(0, Duration.ofSeconds(1)))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void rejectsNullBackoff() {
		assertThatThrownBy(() -> new RetryPolicy(1, null))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void rejectsNegativeBackoff() {
		assertThatThrownBy(() -> new RetryPolicy(1, Duration.ofSeconds(-1)))
				.isInstanceOf(IllegalArgumentException.class);
	}
}
