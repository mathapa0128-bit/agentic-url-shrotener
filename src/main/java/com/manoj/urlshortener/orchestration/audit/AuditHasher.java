package com.manoj.urlshortener.orchestration.audit;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Computes the tamper-evident SHA-256 hash for an {@link AuditEvent}, given every field
 * except the hash itself. The encoding is unambiguous: every variable-length field is
 * written as a 4-byte big-endian length followed by its UTF-8 bytes, so concatenation
 * boundaries can never be confused (e.g. {@code "ab","c"} and {@code "a","bc"} always hash
 * differently).
 */
public final class AuditHasher {

	/** The {@code previousHash} of the first event recorded for any run. */
	public static final String GENESIS_HASH = "0".repeat(64);

	private AuditHasher() {
		throw new UnsupportedOperationException("AuditHasher is a utility class and cannot be instantiated");
	}

	public static String hash(long sequence, String runId, String nodeId, AuditEventType type, String actor,
			Map<String, String> details, Instant timestamp, String previousHash) {
		Objects.requireNonNull(runId, "runId must not be null");
		Objects.requireNonNull(type, "type must not be null");
		Objects.requireNonNull(actor, "actor must not be null");
		Objects.requireNonNull(timestamp, "timestamp must not be null");
		Objects.requireNonNull(previousHash, "previousHash must not be null");

		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		writeField(buffer, Long.toString(sequence));
		writeField(buffer, runId);
		if (nodeId == null) {
			buffer.write(0);
		} else {
			buffer.write(1);
			writeField(buffer, nodeId);
		}
		writeField(buffer, type.name());
		writeField(buffer, actor);

		if (details != null) {
			for (Map.Entry<String, String> entry : details.entrySet()) {
				if (entry.getKey() == null || entry.getValue() == null) {
					throw new IllegalArgumentException("details must not contain null keys or values");
				}
			}
		}
		Map<String, String> sortedDetails = details == null ? Map.of() : new TreeMap<>(details);
		writeInt(buffer, sortedDetails.size());
		for (Map.Entry<String, String> entry : sortedDetails.entrySet()) {
			writeField(buffer, entry.getKey());
			writeField(buffer, entry.getValue());
		}

		writeField(buffer, timestamp.toString());
		writeField(buffer, previousHash);

		return sha256Hex(buffer.toByteArray());
	}

	private static void writeField(ByteArrayOutputStream out, String value) {
		byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
		writeInt(out, bytes.length);
		out.write(bytes, 0, bytes.length);
	}

	private static void writeInt(ByteArrayOutputStream out, int value) {
		out.write((value >>> 24) & 0xFF);
		out.write((value >>> 16) & 0xFF);
		out.write((value >>> 8) & 0xFF);
		out.write(value & 0xFF);
	}

	private static String sha256Hex(byte[] content) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(digest.digest(content));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 algorithm not available", e);
		}
	}
}
