package com.manoj.urlshortener.orchestration.approval;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApprovalBoardTest {

	private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

	private final ApprovalBoard board = new ApprovalBoard();
	private final List<ApprovalResponse> received = new ArrayList<>();

	private static ApprovalResponse approve(String by) {
		return new ApprovalResponse(ApprovalChoice.APPROVE, by, "ok");
	}

	@Test
	void decideResolvesThePendingApprovalOnceAndNotifiesTheEngine() {
		board.request("run-1", "B", "needs approval", T0, received::add);

		assertThat(board.find("run-1", "B")).isPresent();
		assertThat(board.decide("run-1", "B", approve("alice"))).isTrue();

		assertThat(received).hasSize(1);
		assertThat(received.get(0).decidedBy()).isEqualTo("alice");
		assertThat(board.find("run-1", "B")).isEmpty();
		assertThat(board.decide("run-1", "B", approve("bob"))).isFalse();
		assertThat(received).hasSize(1);
	}

	@Test
	void decidingSomethingThatIsNotWaitingReturnsFalse() {
		assertThat(board.decide("run-1", "nope", approve("alice"))).isFalse();
	}

	@Test
	void cancelAndDecideCannotBothWin() {
		board.request("run-1", "B", "needs approval", T0, received::add);

		assertThat(board.cancel("run-1", "B")).isTrue();
		assertThat(board.decide("run-1", "B", approve("alice"))).isFalse();
		assertThat(received).isEmpty();

		board.request("run-1", "C", "needs approval", T0, received::add);
		assertThat(board.decide("run-1", "C", approve("alice"))).isTrue();
		assertThat(board.cancel("run-1", "C")).isFalse();
	}

	@Test
	void sameNodeOfTheSameRunCannotWaitTwiceButOtherRunsCan() {
		board.request("run-1", "B", "needs approval", T0, received::add);

		assertThatThrownBy(() -> board.request("run-1", "B", "again", T0, received::add))
				.isInstanceOf(IllegalStateException.class);
		board.request("run-2", "B", "other run", T0, received::add);
		assertThat(board.pending()).hasSize(2);
	}

	@Test
	void pendingListsOldestFirst() {
		board.request("run-1", "late", "r", T0.plusSeconds(5), received::add);
		board.request("run-1", "early", "r", T0, received::add);

		assertThat(board.pending()).extracting(PendingApproval::nodeId).containsExactly("early", "late");
	}

	@Test
	void responseValidatesItsFields() {
		assertThatThrownBy(() -> new ApprovalResponse(null, "alice", "")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new ApprovalResponse(ApprovalChoice.APPROVE, " ", ""))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new ApprovalResponse(ApprovalChoice.APPROVE, "x".repeat(101), ""))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new ApprovalResponse(ApprovalChoice.APPROVE, "alice", "x".repeat(1001)))
				.isInstanceOf(IllegalArgumentException.class);
		assertThat(new ApprovalResponse(ApprovalChoice.APPROVE, "alice", null).comment()).isEmpty();
	}
}
