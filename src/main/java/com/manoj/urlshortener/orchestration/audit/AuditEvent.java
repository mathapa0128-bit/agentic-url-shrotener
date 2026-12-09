package com.manoj.urlshortener.orchestration.audit;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * A single tamper-evident entry in a workflow's audit trail. Events for the same
 * {@code runId} form a hash chain: each event's {@code previousHash} must equal the prior
 * event's {@code hash} (or {@link AuditHasher#GENESIS_HASH} for the first), and its own
 * {@code hash} must be {@link AuditHasher#hash} of its other fields.
 */
public record AuditEvent(long sequence, String runId, String nodeId, AuditEventType type, String actor,
		Map<String, String> details, Instant timestamp, String previousHash, String hash) {

	private static final Pattern HEX_64 = Pattern.compile("^[0-9a-f]{64}$");

	public AuditEvent {
		if (sequence < 1) {
			throw new IllegalArgumentException("sequence must be >= 1, was " + sequence);
		}
		if (runId == null || runId.isBlank()) {
			throw new IllegalArgumentException("runId must not be blank");
		}
		if (nodeId != null && nodeId.isBlank()) {
			throw new IllegalArgumentException("nodeId must not be blank when present");
		}
		Objects.requireNonNull(type, "type must not be null");
		if (actor == null || actor.isBlank()) {
			throw new IllegalArgumentException("actor must not be blank");
		}
		details = sortedCopy(details);
		Objects.requireNonNull(timestamp, "timestamp must not be null");
		requireHash(previousHash, "previousHash");
		requireHash(hash, "hash");
	}

	private static Map<String, String> sortedCopy(Map<String, String> details) {
		if (details == null) {
			return Map.of();
		}
		TreeMap<String, String> sorted = new TreeMap<>();
		for (Map.Entry<String, String> entry : details.entrySet()) {
			if (entry.getKey() == null || entry.getValue() == null) {
				throw new IllegalArgumentException("details must not contain null keys or values");
			}
			sorted.put(entry.getKey(), entry.getValue());
		}
		return Collections.unmodifiableMap(sorted);
	}

	private static void requireHash(String value, String fieldName) {
		if (value == null || !HEX_64.matcher(value).matches()) {
			throw new IllegalArgumentException(fieldName + " must be 64 lowercase hex characters, was " + value);
		}
	}
}
