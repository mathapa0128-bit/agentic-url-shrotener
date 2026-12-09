package com.manoj.urlshortener.orchestration.audit;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Renders an audit chain (or a slice of one) to pretty-printed JSON, either as a string or
 * written to a file named after the run id.
 */
public final class AuditJsonExporter {

	private static final Pattern RUN_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

	private final ObjectMapper mapper = JsonMapper.builder().build();

	public String toJson(String runId, List<AuditEvent> events) {
		ObjectNode root = mapper.createObjectNode();
		root.put("runId", runId);
		root.put("eventCount", events.size());
		root.put("headHash", events.isEmpty() ? AuditHasher.GENESIS_HASH : events.get(events.size() - 1).hash());

		ArrayNode eventsNode = root.putArray("events");
		for (AuditEvent event : events) {
			eventsNode.add(toNode(event));
		}

		try {
			return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
		} catch (JacksonException e) {
			throw new IllegalStateException("Failed to serialize audit events to JSON", e);
		}
	}

	private ObjectNode toNode(AuditEvent event) {
		ObjectNode node = mapper.createObjectNode();
		node.put("sequence", event.sequence());
		node.put("runId", event.runId());
		if (event.nodeId() == null) {
			node.putNull("nodeId");
		} else {
			node.put("nodeId", event.nodeId());
		}
		node.put("type", event.type().name());
		node.put("actor", event.actor());

		ObjectNode detailsNode = node.putObject("details");
		for (Map.Entry<String, String> entry : event.details().entrySet()) {
			detailsNode.put(entry.getKey(), entry.getValue());
		}

		node.put("timestamp", event.timestamp().toString());
		node.put("previousHash", event.previousHash());
		node.put("hash", event.hash());
		return node;
	}

	/**
	 * Writes {@code <runId>.audit.json} inside {@code directory} (created if necessary) and
	 * returns the file's path. Validates {@code runId} first so a hostile value (e.g.
	 * {@code "../escape"}) can never cause a write outside {@code directory}.
	 */
	public Path export(Path directory, InMemoryAuditLog log, String runId) {
		if (runId == null || !RUN_ID_PATTERN.matcher(runId).matches()) {
			throw new IllegalArgumentException("runId must match [A-Za-z0-9_-]{1,64}, was " + runId);
		}

		String json = toJson(runId, log.events(runId));
		try {
			Files.createDirectories(directory);
			Path path = directory.resolve(runId + ".audit.json");
			Files.writeString(path, json, StandardCharsets.UTF_8);
			return path;
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to export audit log for run '" + runId + "'", e);
		}
	}
}
