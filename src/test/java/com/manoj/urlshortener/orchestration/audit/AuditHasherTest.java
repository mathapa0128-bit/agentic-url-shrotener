package com.manoj.urlshortener.orchestration.audit;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AuditHasherTest {

	private static final String GENESIS = AuditHasher.GENESIS_HASH;
	private static final Instant TIMESTAMP = Instant.parse("2024-01-01T00:00:00Z");

	@Test
	void sameInputGivesSameHash() {
		String first = hashOf("run-1", "node-1", "alice", Map.of("k", "v"));
		String second = hashOf("run-1", "node-1", "alice", Map.of("k", "v"));

		assertThat(first).isEqualTo(second);
	}

	@Test
	void changingSequenceChangesHash() {
		String base = AuditHasher.hash(1, "run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of(),
				TIMESTAMP, GENESIS);
		String changed = AuditHasher.hash(2, "run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of(),
				TIMESTAMP, GENESIS);

		assertThat(base).isNotEqualTo(changed);
	}

	@Test
	void changingRunIdChangesHash() {
		assertThat(hashOf("run-1", "node-1", "alice", Map.of()))
				.isNotEqualTo(hashOf("run-2", "node-1", "alice", Map.of()));
	}

	@Test
	void changingNodeIdChangesHash() {
		assertThat(hashOf("run-1", "node-1", "alice", Map.of()))
				.isNotEqualTo(hashOf("run-1", "node-2", "alice", Map.of()));
	}

	@Test
	void changingActorChangesHash() {
		assertThat(hashOf("run-1", "node-1", "alice", Map.of()))
				.isNotEqualTo(hashOf("run-1", "node-1", "bob", Map.of()));
	}

	@Test
	void changingTypeChangesHash() {
		String base = AuditHasher.hash(1, "run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of(),
				TIMESTAMP, GENESIS);
		String changed = AuditHasher.hash(1, "run-1", "node-1", AuditEventType.RUN_FINISHED, "alice", Map.of(),
				TIMESTAMP, GENESIS);

		assertThat(base).isNotEqualTo(changed);
	}

	@Test
	void changingTimestampChangesHash() {
		String base = AuditHasher.hash(1, "run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of(),
				TIMESTAMP, GENESIS);
		String changed = AuditHasher.hash(1, "run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of(),
				TIMESTAMP.plusSeconds(1), GENESIS);

		assertThat(base).isNotEqualTo(changed);
	}

	@Test
	void changingPreviousHashChangesHash() {
		String base = AuditHasher.hash(1, "run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of(),
				TIMESTAMP, GENESIS);
		String changed = AuditHasher.hash(1, "run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of(),
				TIMESTAMP, "1".repeat(64));

		assertThat(base).isNotEqualTo(changed);
	}

	@Test
	void changingDetailsChangesHash() {
		assertThat(hashOf("run-1", "node-1", "alice", Map.of("k", "v")))
				.isNotEqualTo(hashOf("run-1", "node-1", "alice", Map.of("k", "v2")));
	}

	@Test
	void nullNodeIdHashesDifferentlyFromAnyPresentValue() {
		String withNullNode = AuditHasher.hash(1, "run-1", null, AuditEventType.RUN_STARTED, "alice", Map.of(),
				TIMESTAMP, GENESIS);
		String withEmptyNode = AuditHasher.hash(1, "run-1", "x", AuditEventType.RUN_STARTED, "alice", Map.of(),
				TIMESTAMP, GENESIS);

		// A blank/empty nodeId is rejected by AuditEvent's own validation, but AuditHasher
		// itself just needs to prove that "absent" and "present" encode unambiguously.
		assertThat(withNullNode).isNotEqualTo(withEmptyNode);
	}

	@Test
	void encodingIsUnambiguousAcrossFieldBoundaries() {
		// "ab","c" vs "a","bc" concatenate to the same raw bytes without length prefixing;
		// the hasher must still tell them apart.
		String abC = AuditHasher.hash(1, "ab", "node-1", AuditEventType.RUN_STARTED, "c", Map.of(), TIMESTAMP,
				GENESIS);
		String aBc = AuditHasher.hash(1, "a", "node-1", AuditEventType.RUN_STARTED, "bc", Map.of(), TIMESTAMP,
				GENESIS);

		assertThat(abC).isNotEqualTo(aBc);
	}

	@Test
	void detailsOrderDoesNotAffectHash() {
		Map<String, String> firstOrder = new java.util.LinkedHashMap<>();
		firstOrder.put("a", "1");
		firstOrder.put("b", "2");

		Map<String, String> secondOrder = new java.util.LinkedHashMap<>();
		secondOrder.put("b", "2");
		secondOrder.put("a", "1");

		assertThat(hashOf("run-1", "node-1", "alice", firstOrder)).isEqualTo(hashOf("run-1", "node-1", "alice", secondOrder));
	}

	@Test
	void hashIsLowercaseHex64Characters() {
		String hash = hashOf("run-1", "node-1", "alice", Map.of());

		assertThat(hash).hasSize(64).matches("^[0-9a-f]{64}$");
	}

	private static String hashOf(String runId, String nodeId, String actor, Map<String, String> details) {
		return AuditHasher.hash(1, runId, nodeId, AuditEventType.RUN_STARTED, actor, details, TIMESTAMP, GENESIS);
	}

	@Test
	void hashesMatchPinnedValuesSoTheEncodingCannotChangeSilently() {
		String first = AuditHasher.hash(1, "run-1", null, AuditEventType.RUN_STARTED, "orchestrator", Map.of(),
				Instant.parse("2024-01-01T00:00:00Z"), GENESIS);
		String second = AuditHasher.hash(2, "run-1", "node-1", AuditEventType.NODE_OUTCOME, "agent-x",
				Map.of("beta", "2", "alpha", "1"), Instant.parse("2024-01-01T00:00:01Z"), first);

		assertThat(first).isEqualTo("c0b2ee4ec44ce23f066553ed535d4e22d2416aea949bafdc30f4bb91ffde6eed");
		assertThat(second).isEqualTo("9150730274948fdc43d96923e7b443be19f6cb0ae6db15b68cd133d6d2ed9a98");
	}

	@Test
	void absentNodeIdAndEmptyNodeIdHashDifferently() {
		String absent = AuditHasher.hash(1, "run-1", null, AuditEventType.RUN_STARTED, "alice", Map.of(),
				Instant.parse("2024-01-01T00:00:00Z"), GENESIS);
		String empty = AuditHasher.hash(1, "run-1", "", AuditEventType.RUN_STARTED, "alice", Map.of(),
				Instant.parse("2024-01-01T00:00:00Z"), GENESIS);

		assertThat(absent).isNotEqualTo(empty);
	}
}
