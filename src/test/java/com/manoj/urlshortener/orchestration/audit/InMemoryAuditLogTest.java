package com.manoj.urlshortener.orchestration.audit;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemoryAuditLogTest {

	private final Clock clock = Clock.fixed(Instant.parse("2024-01-01T00:00:00Z"), ZoneOffset.UTC);

	@Test
	void firstEventLinksToGenesisHashAndHasSequenceOne() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);

		AuditEvent event = log.record("run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of());

		assertThat(event.sequence()).isEqualTo(1);
		assertThat(event.previousHash()).isEqualTo(AuditHasher.GENESIS_HASH);
		assertThat(log.headHash("run-1")).isEqualTo(event.hash());
	}

	@Test
	void eachLaterEventLinksToThePriorEventsHash() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);

		AuditEvent first = log.record("run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of());
		AuditEvent second = log.record("run-1", "node-2", AuditEventType.NODE_TRANSITION, "alice", Map.of());
		AuditEvent third = log.record("run-1", "node-3", AuditEventType.NODE_OUTCOME, "alice", Map.of());

		assertThat(second.sequence()).isEqualTo(2);
		assertThat(second.previousHash()).isEqualTo(first.hash());
		assertThat(third.sequence()).isEqualTo(3);
		assertThat(third.previousHash()).isEqualTo(second.hash());
	}

	@Test
	void separateRunsHaveIndependentChains() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);

		AuditEvent runOneFirst = log.record("run-1", null, AuditEventType.RUN_STARTED, "alice", Map.of());
		AuditEvent runTwoFirst = log.record("run-2", null, AuditEventType.RUN_STARTED, "bob", Map.of());
		AuditEvent runOneSecond = log.record("run-1", null, AuditEventType.RUN_FINISHED, "alice", Map.of());

		assertThat(runOneFirst.sequence()).isEqualTo(1);
		assertThat(runTwoFirst.sequence()).isEqualTo(1);
		assertThat(runOneSecond.sequence()).isEqualTo(2);
		assertThat(log.events("run-1")).hasSize(2);
		assertThat(log.events("run-2")).hasSize(1);
	}

	@Test
	void eventsReturnsEmptyListForUnknownRun() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);

		assertThat(log.events("unknown")).isEmpty();
		assertThat(log.headHash("unknown")).isEqualTo(AuditHasher.GENESIS_HASH);
	}

	@Test
	void invalidRunIdIsRejected() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);

		assertThatThrownBy(() -> log.record("../x", null, AuditEventType.RUN_STARTED, "alice", Map.of()))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void verifyPassesForAnUntouchedLog() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		recordEvents(log, "run-1", 5);

		VerificationResult result = log.verify("run-1");

		assertThat(result.valid()).isTrue();
		assertThat(result.firstBadSequence()).isNull();
	}

	@Test
	void verifyPassesForAnEmptyRun() {
		VerificationResult result = InMemoryAuditLog.verify(List.of());

		assertThat(result.valid()).isTrue();
	}

	@Test
	void tamperedDetailsAreDetected() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		List<AuditEvent> events = new ArrayList<>(recordEvents(log, "run-1", 5));

		AuditEvent original = events.get(2);
		events.set(2, new AuditEvent(original.sequence(), original.runId(), original.nodeId(), original.type(),
				original.actor(), Map.of("tampered", "true"), original.timestamp(), original.previousHash(),
				original.hash()));

		VerificationResult result = InMemoryAuditLog.verify(events);

		assertThat(result.valid()).isFalse();
		assertThat(result.firstBadSequence()).isEqualTo(3L);
	}

	@Test
	void deletingAMiddleEventIsDetected() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		List<AuditEvent> events = new ArrayList<>(recordEvents(log, "run-1", 5));

		events.remove(2); // removes the event with sequence 3

		VerificationResult result = InMemoryAuditLog.verify(events);

		assertThat(result.valid()).isFalse();
		assertThat(result.firstBadSequence()).isEqualTo(3L);
	}

	@Test
	void swappingTwoEventsIsDetected() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		List<AuditEvent> events = new ArrayList<>(recordEvents(log, "run-1", 5));

		AuditEvent second = events.get(1);
		events.set(1, events.get(2));
		events.set(2, second);

		VerificationResult result = InMemoryAuditLog.verify(events);

		assertThat(result.valid()).isFalse();
		assertThat(result.firstBadSequence()).isEqualTo(2L);
	}

	@Test
	void insertingAForgedEventIsDetected() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		List<AuditEvent> events = new ArrayList<>(recordEvents(log, "run-1", 5));

		AuditEvent real = events.get(2);
		// Self-consistent forgery: its own hash matches its own (altered) content, so it
		// passes the "stored hash equals recomputed hash" check on its own row...
		String forgedHash = AuditHasher.hash(real.sequence(), real.runId(), real.nodeId(), real.type(), "mallory",
				real.details(), real.timestamp(), real.previousHash());
		AuditEvent forged = new AuditEvent(real.sequence(), real.runId(), real.nodeId(), real.type(), "mallory",
				real.details(), real.timestamp(), real.previousHash(), forgedHash);
		events.set(2, forged);

		// ...but the next real event's previousHash was computed against the ORIGINAL
		// event's hash, so the forgery is caught one step later, at the link to sequence 4.
		VerificationResult result = InMemoryAuditLog.verify(events);

		assertThat(result.valid()).isFalse();
		assertThat(result.firstBadSequence()).isEqualTo(4L);
	}

	@Test
	void changingAStoredHashIsDetected() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		List<AuditEvent> events = new ArrayList<>(recordEvents(log, "run-1", 5));

		AuditEvent original = events.get(1);
		String bogusHash = original.hash().equals("1".repeat(64)) ? "2".repeat(64) : "1".repeat(64);
		events.set(1, new AuditEvent(original.sequence(), original.runId(), original.nodeId(), original.type(),
				original.actor(), original.details(), original.timestamp(), original.previousHash(), bogusHash));

		VerificationResult result = InMemoryAuditLog.verify(events);

		assertThat(result.valid()).isFalse();
		assertThat(result.firstBadSequence()).isEqualTo(2L);
	}

	@Test
	void truncatingTheTailStillVerifiesAsValid() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		List<AuditEvent> events = new ArrayList<>(recordEvents(log, "run-1", 5));

		List<AuditEvent> truncated = events.subList(0, 3);

		// A truncated prefix is, by itself, a perfectly valid chain: verify() has no way to
		// know events are missing from the end. This is why headHash() must be checked
		// separately (e.g. against an externally stored or published head) to catch
		// truncation/rollback attacks.
		VerificationResult result = InMemoryAuditLog.verify(truncated);

		assertThat(result.valid()).isTrue();
	}

	@RepeatedTest(20)
	@Timeout(10)
	void concurrentRecordingProducesAGapFreeVerifiableChain() throws InterruptedException {
		InMemoryAuditLog log = new InMemoryAuditLog(Clock.systemUTC());
		int threadCount = 8;
		int eventsPerThread = 50;
		CountDownLatch startLatch = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(threadCount);
		try {
			List<java.util.concurrent.Future<?>> futures = IntStream.range(0, threadCount)
					.mapToObj(threadIndex -> executor.submit(() -> {
						try {
							startLatch.await();
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							return;
						}
						for (int i = 0; i < eventsPerThread; i++) {
							log.record("run-1", "node-" + threadIndex, AuditEventType.NODE_TRANSITION,
									"thread-" + threadIndex, Map.of("i", Integer.toString(i)));
						}
					}))
					.collect(Collectors.toList());

			startLatch.countDown();
			for (java.util.concurrent.Future<?> future : futures) {
				future.get(9, TimeUnit.SECONDS);
			}
		} catch (Exception e) {
			throw new AssertionError("concurrent recording failed", e);
		} finally {
			executor.shutdown();
		}

		List<AuditEvent> events = log.events("run-1");
		assertThat(events).hasSize(threadCount * eventsPerThread);
		List<Long> sequences = events.stream().map(AuditEvent::sequence).collect(Collectors.toList());
		List<Long> expectedSequences = java.util.stream.LongStream.rangeClosed(1, (long) threadCount * eventsPerThread)
				.boxed().collect(Collectors.toList());
		assertThat(sequences).isEqualTo(expectedSequences);

		assertThat(InMemoryAuditLog.verify(events).valid()).isTrue();
	}

	private static List<AuditEvent> recordEvents(InMemoryAuditLog log, String runId, int count) {
		List<AuditEvent> events = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			events.add(log.record(runId, "node-" + i, AuditEventType.NODE_TRANSITION, "alice",
					Map.of("index", Integer.toString(i))));
		}
		return events;
	}

	@Test
	void detailsAreKeptInSortedKeyOrderAndAreUnmodifiable() {
		AuditEvent event = new InMemoryAuditLog(clock).record("run-1", "n", AuditEventType.NODE_OUTCOME, "alice",
				Map.of("zeta", "1", "alpha", "2", "mid", "3"));

		assertThat(event.details().keySet()).containsExactly("alpha", "mid", "zeta");
		assertThatThrownBy(() -> event.details().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
	}

	@Test
	void nullDetailKeysOrValuesAreRejectedAndNothingIsRecorded() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		Map<String, String> nullValue = new java.util.HashMap<>();
		nullValue.put("k", null);

		assertThatThrownBy(() -> log.record("run-1", "n", AuditEventType.NODE_OUTCOME, "alice", nullValue))
				.isInstanceOf(IllegalArgumentException.class);
		assertThat(log.events("run-1")).isEmpty();
	}

	@Test
	void headHashCheckAcceptsTheRealHead() {
		InMemoryAuditLog log = threeEvents();

		assertThat(log.verify("run-1", log.headHash("run-1")).valid()).isTrue();
	}

	@Test
	void headHashCheckDetectsEventsRemovedFromTheEnd() {
		InMemoryAuditLog log = threeEvents();
		String savedHead = log.headHash("run-1");
		List<AuditEvent> truncated = new ArrayList<>(log.events("run-1")).subList(0, 2);

		assertThat(InMemoryAuditLog.verify(truncated).valid()).isTrue();
		VerificationResult result = InMemoryAuditLog.verify(truncated, savedHead);
		assertThat(result.valid()).isFalse();
		assertThat(result.firstBadSequence()).isEqualTo(3);
	}

	@Test
	void headHashCheckDetectsEventsAddedAfterTheSavedHead() {
		InMemoryAuditLog log = threeEvents();
		String savedHead = log.headHash("run-1");
		log.record("run-1", "n4", AuditEventType.NODE_OUTCOME, "alice", Map.of());

		VerificationResult result = log.verify("run-1", savedHead);
		assertThat(result.valid()).isFalse();
		assertThat(result.firstBadSequence()).isEqualTo(4);
	}

	@Test
	void headHashCheckOnEmptyLogOnlyAcceptsTheGenesisHash() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);

		assertThat(log.verify("run-1", AuditHasher.GENESIS_HASH).valid()).isTrue();
		VerificationResult result = log.verify("run-1", "a".repeat(64));
		assertThat(result.valid()).isFalse();
		assertThat(result.firstBadSequence()).isEqualTo(1);
	}

	@Test
	void genesisHeadIsRejectedWhenEventsExist() {
		VerificationResult result = threeEvents().verify("run-1", AuditHasher.GENESIS_HASH);

		assertThat(result.valid()).isFalse();
		assertThat(result.firstBadSequence()).isEqualTo(1);
	}

	@Test
	void brokenChainIsReportedBeforeTheHeadHashIsChecked() {
		InMemoryAuditLog log = threeEvents();
		List<AuditEvent> events = new ArrayList<>(log.events("run-1"));
		AuditEvent first = events.get(0);
		events.set(0, new AuditEvent(first.sequence(), first.runId(), first.nodeId(), first.type(), "mallory",
				first.details(), first.timestamp(), first.previousHash(), first.hash()));

		VerificationResult result = InMemoryAuditLog.verify(events, log.headHash("run-1"));
		assertThat(result.valid()).isFalse();
		assertThat(result.firstBadSequence()).isEqualTo(1);
	}

	@Test
	void headHashMustNotBeNull() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);

		assertThatThrownBy(() -> log.verify("run-1", null)).isInstanceOf(NullPointerException.class);
	}

	@Test
	void invalidVerificationResultMustExplainWhy() {
		assertThatThrownBy(() -> VerificationResult.invalid(1, " ")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> VerificationResult.invalid(1, null)).isInstanceOf(IllegalArgumentException.class);
	}

	private InMemoryAuditLog threeEvents() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		log.record("run-1", "n1", AuditEventType.RUN_STARTED, "alice", Map.of());
		log.record("run-1", "n2", AuditEventType.NODE_TRANSITION, "alice", Map.of());
		log.record("run-1", "n3", AuditEventType.NODE_OUTCOME, "alice", Map.of());
		return log;
	}
}
