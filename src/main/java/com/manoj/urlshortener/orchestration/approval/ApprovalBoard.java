package com.manoj.urlshortener.orchestration.approval;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Where nodes wait for a human. The engine registers a pending approval together with a callback;
 * whoever decides (for example a REST endpoint) calls {@link #decide}. A pending approval is
 * resolved exactly once: by a decision, or by {@link #cancel} (timeout or safe-stop), never both,
 * because both remove it under the same lock and only the caller that removed it acts.
 * No thread waits on the board; the callback just hands the decision back to the engine.
 */
public final class ApprovalBoard {

	private record Key(String runId, String nodeId) {
	}

	private record Entry(PendingApproval pending, Consumer<ApprovalResponse> onDecided) {
	}

	private final Map<Key, Entry> entries = new LinkedHashMap<>();

	/** Registers a pending approval; fails if the same node of the same run is already waiting. */
	public void request(String runId, String nodeId, String reason, Instant requestedAt,
			Consumer<ApprovalResponse> onDecided) {
		Objects.requireNonNull(onDecided, "onDecided must not be null");
		PendingApproval pending = new PendingApproval(runId, nodeId, reason, requestedAt);
		synchronized (this) {
			Key key = new Key(runId, nodeId);
			if (entries.containsKey(key)) {
				throw new IllegalStateException("node '" + nodeId + "' of run '" + runId + "' is already waiting");
			}
			entries.put(key, new Entry(pending, onDecided));
		}
	}

	public synchronized List<PendingApproval> pending() {
		List<PendingApproval> all = new ArrayList<>();
		entries.values().forEach(entry -> all.add(entry.pending()));
		all.sort(Comparator.comparing(PendingApproval::requestedAt).thenComparing(PendingApproval::runId)
				.thenComparing(PendingApproval::nodeId));
		return all;
	}

	public synchronized Optional<PendingApproval> find(String runId, String nodeId) {
		Entry entry = entries.get(new Key(runId, nodeId));
		return entry == null ? Optional.empty() : Optional.of(entry.pending());
	}

	/**
	 * Resolves a pending approval with a human decision and tells the engine.
	 *
	 * @return false if nothing was waiting (already decided, cancelled, or never requested)
	 */
	public boolean decide(String runId, String nodeId, ApprovalResponse response) {
		Objects.requireNonNull(response, "response must not be null");
		Entry entry;
		synchronized (this) {
			entry = entries.remove(new Key(runId, nodeId));
		}
		if (entry == null) {
			return false;
		}
		entry.onDecided().accept(response);
		return true;
	}

	/**
	 * Withdraws a pending approval without a decision (timeout or safe-stop).
	 *
	 * @return true if it was still waiting, so the caller owns the outcome; false if a human
	 *         decided first and the engine will receive that decision instead
	 */
	public synchronized boolean cancel(String runId, String nodeId) {
		return entries.remove(new Key(runId, nodeId)) != null;
	}
}
