package com.manoj.urlshortener.orchestration.audit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditJsonExporterTest {

	private final Clock clock = Clock.fixed(Instant.parse("2024-01-01T00:00:00Z"), ZoneOffset.UTC);
	private final AuditJsonExporter exporter = new AuditJsonExporter();
	private final JsonMapper mapper = JsonMapper.builder().build();

	@Test
	void jsonContainsFieldsInOrderWithEventCountAndHeadHash() {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		AuditEvent first = log.record("run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of("k", "v"));
		AuditEvent second = log.record("run-1", null, AuditEventType.RUN_FINISHED, "alice", Map.of());

		String json = exporter.toJson("run-1", log.events("run-1"));
		JsonNode root = mapper.readTree(json);

		assertThat(fieldNames(root)).containsExactly("runId", "eventCount", "headHash", "events");
		assertThat(root.get("runId").asString()).isEqualTo("run-1");
		assertThat(root.get("eventCount").asInt()).isEqualTo(2);
		assertThat(root.get("headHash").asString()).isEqualTo(second.hash());

		JsonNode firstEventNode = root.get("events").get(0);
		assertThat(fieldNames(firstEventNode)).containsExactly("sequence", "runId", "nodeId", "type", "actor",
				"details", "timestamp", "previousHash", "hash");
		assertThat(firstEventNode.get("sequence").asLong()).isEqualTo(1L);
		assertThat(firstEventNode.get("nodeId").asString()).isEqualTo("node-1");
		assertThat(firstEventNode.get("details").get("k").asString()).isEqualTo("v");
		assertThat(firstEventNode.get("hash").asString()).isEqualTo(first.hash());

		JsonNode secondEventNode = root.get("events").get(1);
		assertThat(secondEventNode.get("nodeId").isNull()).isTrue();
	}

	@Test
	void headHashIsGenesisWhenThereAreNoEvents() {
		String json = exporter.toJson("run-1", List.of());
		JsonNode root = mapper.readTree(json);

		assertThat(root.get("eventCount").asInt()).isZero();
		assertThat(root.get("headHash").asString()).isEqualTo(AuditHasher.GENESIS_HASH);
		assertThat(root.get("events")).isEmpty();
	}

	@Test
	void exportWritesTheFileToTheTargetDirectory(@TempDir Path tempDir) throws IOException {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);
		log.record("run-1", "node-1", AuditEventType.RUN_STARTED, "alice", Map.of());

		Path written = exporter.export(tempDir, log, "run-1");

		assertThat(written).isEqualTo(tempDir.resolve("run-1.audit.json"));
		assertThat(Files.exists(written)).isTrue();
		String content = Files.readString(written, StandardCharsets.UTF_8);
		JsonNode root = mapper.readTree(content);
		assertThat(root.get("runId").asString()).isEqualTo("run-1");
	}

	@Test
	void exportCreatesTheDirectoryIfMissing() throws IOException {
		Path base = Files.createTempDirectory("audit-export-test");
		try {
			Path nested = base.resolve("nested").resolve("dir");
			InMemoryAuditLog log = new InMemoryAuditLog(clock);
			log.record("run-1", null, AuditEventType.RUN_STARTED, "alice", Map.of());

			Path written = exporter.export(nested, log, "run-1");

			assertThat(Files.exists(written)).isTrue();
		} finally {
			deleteRecursively(base);
		}
	}

	@Test
	void traversalRunIdThrowsAndWritesNothingOutsideTheDirectory(@TempDir Path tempDir) {
		InMemoryAuditLog log = new InMemoryAuditLog(clock);

		assertThatThrownBy(() -> exporter.export(tempDir, log, "../escape"))
				.isInstanceOf(IllegalArgumentException.class);

		Path escapedFile = tempDir.resolveSibling("escape.audit.json");
		assertThat(Files.exists(escapedFile)).isFalse();
		assertThat(tempDir.toFile().listFiles()).isEmpty();
	}

	private static List<String> fieldNames(JsonNode node) {
		return new ArrayList<>(node.propertyNames());
	}

	private static void deleteRecursively(Path path) throws IOException {
		if (!Files.exists(path)) {
			return;
		}
		try (var stream = Files.walk(path)) {
			stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
				try {
					Files.delete(p);
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			});
		}
	}
}
