package com.manoj.urlshortener.orchestration.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;

class NodeStateMachineTest {

    /**
     * Expected legal transitions, written independently of {@link NodeStateMachine}'s
     * production table so this test can catch regressions in that table.
     */
    private static final Set<String> ALLOWED_PAIRS = Set.of(
            "PENDING->READY", "PENDING->SKIPPED", "PENDING->SAFE_STOPPED",
            "READY->RUNNING", "READY->AWAITING_APPROVAL", "READY->SKIPPED", "READY->SAFE_STOPPED",
            "AWAITING_APPROVAL->RUNNING", "AWAITING_APPROVAL->FAILED", "AWAITING_APPROVAL->PENDING",
            "AWAITING_APPROVAL->SAFE_STOPPED",
            "RUNNING->SUCCEEDED", "RUNNING->FAILED", "RUNNING->RETRYING", "RUNNING->SAFE_STOPPED",
            "RETRYING->RUNNING", "RETRYING->FAILED", "RETRYING->SAFE_STOPPED",
            "FAILED->ROLLED_BACK", "FAILED->SAFE_STOPPED",
            "SUCCEEDED->PENDING", "SUCCEEDED->ROLLED_BACK",
            "ROLLED_BACK->PENDING",
            "SKIPPED->PENDING");

    private static Stream<Arguments> allStatePairs() {
        return Stream.of(NodeState.values())
                .flatMap(from -> Stream.of(NodeState.values()).map(to -> Arguments.of(from, to)));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("allStatePairs")
    void isAllowedMatchesExpectedTransitionTable(NodeState from, NodeState to) {
        boolean expected = ALLOWED_PAIRS.contains(from + "->" + to);

        assertThat(NodeStateMachine.isAllowed(from, to)).isEqualTo(expected);
    }

    @Test
    void requireAllowedThrowsWithBothStatesForIllegalTransition() {
        assertThatThrownBy(() -> NodeStateMachine.requireAllowed(NodeState.SUCCEEDED, NodeState.RUNNING))
                .isInstanceOf(IllegalStateTransitionException.class)
                .satisfies(ex -> {
                    IllegalStateTransitionException transitionException = (IllegalStateTransitionException) ex;
                    assertThat(transitionException.from()).isEqualTo(NodeState.SUCCEEDED);
                    assertThat(transitionException.to()).isEqualTo(NodeState.RUNNING);
                });
    }

    @Test
    void requireAllowedDoesNotThrowForLegalTransition() {
        assertThatCode(() -> NodeStateMachine.requireAllowed(NodeState.PENDING, NodeState.READY))
                .doesNotThrowAnyException();
    }

    @Test
    void succeededToRunningIsRejected() {
        assertThat(NodeStateMachine.isAllowed(NodeState.SUCCEEDED, NodeState.RUNNING)).isFalse();
    }

    @Test
    void onlySafeStoppedIsTerminal() {
        for (NodeState state : NodeState.values()) {
            boolean expectedTerminal = state == NodeState.SAFE_STOPPED;
            assertThat(NodeStateMachine.isTerminal(state))
                    .as("isTerminal(%s)", state)
                    .isEqualTo(expectedTerminal);
        }
    }

    @Test
    void allowedFromReturnsImmutableSet() {
        Set<NodeState> allowed = NodeStateMachine.allowedFrom(NodeState.PENDING);

        assertThatThrownBy(() -> allowed.add(NodeState.FAILED))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @EnumSource(NodeState.class)
    void allowedFromMatchesExpectedTableForEveryState(NodeState from) {
        Set<NodeState> expected = Stream.of(NodeState.values())
                .filter(to -> ALLOWED_PAIRS.contains(from + "->" + to))
                .collect(Collectors.toSet());

        assertThat(NodeStateMachine.allowedFrom(from)).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void nullStatesAreRejectedWithClearMessage() {
        assertThatThrownBy(() -> NodeStateMachine.isAllowed(null, NodeState.READY))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("from");
        assertThatThrownBy(() -> NodeStateMachine.requireAllowed(NodeState.PENDING, null))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("to");
        assertThatThrownBy(() -> NodeStateMachine.isTerminal(null))
                .isInstanceOf(NullPointerException.class);
    }
}
