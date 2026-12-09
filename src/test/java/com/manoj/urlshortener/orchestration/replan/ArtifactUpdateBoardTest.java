package com.manoj.urlshortener.orchestration.replan;

import com.manoj.urlshortener.orchestration.model.Artifact;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArtifactUpdateBoardTest {

	private final ArtifactUpdateBoard board = new ArtifactUpdateBoard();

	private static Artifact artifact(int version, String content) {
		return Artifact.of("requirements", version, "user", content);
	}

	@Test
	void submitWakesTheRunAndDrainReturnsUpdatesOldestFirst() {
		AtomicInteger wakes = new AtomicInteger();
		board.bind("run-1", wakes::incrementAndGet);

		assertThat(board.submit("run-1", artifact(2, "two"))).isTrue();
		assertThat(board.submit("run-1", artifact(3, "three"))).isTrue();

		assertThat(wakes).hasValue(2);
		assertThat(board.drain("run-1")).extracting(Artifact::version).containsExactly(2, 3);
		assertThat(board.drain("run-1")).isEmpty();
	}

	@Test
	void submitToARunThatIsNotActiveIsRefused() {
		assertThat(board.submit("nope", artifact(2, "two"))).isFalse();
		assertThat(board.drain("nope")).isEqualTo(List.of());
	}

	@Test
	void runCannotCloseWhileAnUpdateIsWaitingSoNothingIsLost() {
		board.bind("run-1", () -> {
		});
		board.submit("run-1", artifact(2, "two"));

		assertThat(board.closeIfEmpty("run-1")).isFalse();
		assertThat(board.submit("run-1", artifact(3, "three"))).isTrue();
		board.drain("run-1");
		assertThat(board.closeIfEmpty("run-1")).isTrue();
		assertThat(board.submit("run-1", artifact(4, "four"))).isFalse();
	}

	@Test
	void sameRunCannotBeBoundTwice() {
		board.bind("run-1", () -> {
		});

		assertThatThrownBy(() -> board.bind("run-1", () -> {
		})).isInstanceOf(IllegalStateException.class);
		board.unbind("run-1");
		board.bind("run-1", () -> {
		});
	}
}
