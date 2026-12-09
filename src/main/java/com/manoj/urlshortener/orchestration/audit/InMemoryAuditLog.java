package com.manoj.urlshortener.orchestration.audit;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * An in-memory, thread-safe {@link AuditSink} that maintains one hash chain per run id.
 * Every call to {@link #record} is synchronized, so concurrent callers always see a
 * consistent, gap-free sequence and a correctly linked chain.
 */
public final class InMemoryAuditLog implements AuditSink {

	private static final Pattern RUN_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

	private final Clock clock;
	private final Map<String, List<AuditEvent>> eventsByRun = new HashMap<>();

	public InMemoryAuditLog(Clock clock) {
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
	}

	@Override
	public synchronized AuditEvent record(String runId, String nodeId, AuditEventType type, String actor,
			Map<String, String> details) {
		requireValidRunId(runId);
		List<AuditEvent> existing = eventsByRun.computeIfAbsent(runId, id -> new ArrayList<>());

		long sequence = existing.size() + 1L;
		String previousHash = existing.isEmpty() ? AuditHasher.GENESIS_HASH : existing.get(existing.size() - 1).hash();
		Instant timestamp = clock.instant();
		String hash = AuditHasher.hash(sequence, runId, nodeId, type, actor, details, timestamp, previousHash);

		AuditEvent event = new AuditEvent(sequence, runId, nodeId, type, actor, details, timestamp, previousHash,
				hash);
		existing.add(event);
		return event;
	}

	public synchronized List<AuditEvent> events(String runId) {
		return List.copyOf(eventsByRun.getOrDefault(runId, List.of()));
	}

	@Override
	public synchronized String headHash(String runId) {
		List<AuditEvent> existing = eventsByRun.get(runId);
		return (existing == null || existing.isEmpty()) ? AuditHasher.GENESIS_HASH
				: existing.get(existing.size() - 1).hash();
	}

	public synchronized VerificationResult verify(String runId) {
		return verify(events(runId));
	}

	public synchronized VerificationResult verify(String runId, String expectedHeadHash) {
		return verify(events(runId), expectedHeadHash);
	}

	/**
	 * Verifies the chain and also that its last event is exactly {@code expectedHeadHash}, a
	 * value saved elsewhere (for example in the run report). This is what detects events
	 * removed from the end of a chain, which {@link #verify(List)} alone cannot see.
	 */
	public static VerificationResult verify(List<AuditEvent> events, String expectedHeadHash) {
		Objects.requireNonNull(expectedHeadHash, "expectedHeadHash must not be null");
		VerificationResult chain = verify(events);
		if (!chain.valid()) {
			return chain;
		}
		List<AuditEvent> chainEvents = events == null ? List.of() : events;
		if (expectedHeadHash.equals(AuditHasher.GENESIS_HASH)) {
			return chainEvents.isEmpty() ? VerificationResult.ok()
					: VerificationResult.invalid(1, "events exist but an empty log was expected");
		}
		for (int i = 0; i < chainEvents.size(); i++) {
			if (chainEvents.get(i).hash().equals(expectedHeadHash)) {
				return i == chainEvents.size() - 1 ? VerificationResult.ok()
						: VerificationResult.invalid(i + 2L, "events exist after the expected head hash");
			}
		}
		return VerificationResult.invalid(chainEvents.size() + 1L,
				"expected head hash not found: events are missing from the end of the chain");
	}

	/**
	 * Verifies that {@code events} form a single, gap-free, correctly hash-linked chain
	 * starting from {@link AuditHasher#GENESIS_HASH}. Stops at the first problem found and
	 * reports the (1-based) sequence number at which it occurred.
	 */
	public static VerificationResult verify(List<AuditEvent> events) {
		if (events == null || events.isEmpty()) {
			return VerificationResult.ok();
		}

		String runId = events.get(0).runId();
		String expectedPreviousHash = AuditHasher.GENESIS_HASH;

		for (int i = 0; i < events.size(); i++) {
			AuditEvent event = events.get(i);
			long expectedSequence = i + 1L;

			if (event.sequence() != expectedSequence) {
				return VerificationResult.invalid(expectedSequence,
						"expected sequence " + expectedSequence + " but found " + event.sequence());
			}
			if (!event.runId().equals(runId)) {
				return VerificationResult.invalid(expectedSequence,
						"event belongs to run '" + event.runId() + "' but the chain started with run '" + runId
								+ "'");
			}
			if (!event.previousHash().equals(expectedPreviousHash)) {
				return VerificationResult.invalid(expectedSequence,
						"previousHash does not link to the preceding event's hash");
			}

			String recomputedHash = AuditHasher.hash(event.sequence(), event.runId(), event.nodeId(), event.type(),
					event.actor(), event.details(), event.timestamp(), event.previousHash());
			if (!recomputedHash.equals(event.hash())) {
				return VerificationResult.invalid(expectedSequence,
						"stored hash does not match the recomputed hash");
			}

			expectedPreviousHash = event.hash();
		}

		return VerificationResult.ok();
	}

	private static void requireValidRunId(String runId) {
		if (runId == null || !RUN_ID_PATTERN.matcher(runId).matches()) {
			throw new IllegalArgumentException("runId must match [A-Za-z0-9_-]{1,64}, was " + runId);
		}
	}
}
