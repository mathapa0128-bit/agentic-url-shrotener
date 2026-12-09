package com.manoj.urlshortener.orchestration.engine;

import com.manoj.urlshortener.orchestration.replan.ArtifactUpdateBoard;

import java.util.Objects;

/**
 * Lets a running workflow accept changed input artifacts. {@code maxReplans} bounds how many changes
 * one run will act on, so a flapping input cannot keep a run re-doing its work forever.
 */
public record ReplanConfig(ArtifactUpdateBoard board, int maxReplans) {

	public ReplanConfig {
		Objects.requireNonNull(board, "board must not be null");
		if (maxReplans < 0) {
			throw new IllegalArgumentException("maxReplans must be >= 0, was " + maxReplans);
		}
	}
}
