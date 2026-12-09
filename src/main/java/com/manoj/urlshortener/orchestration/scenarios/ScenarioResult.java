package com.manoj.urlshortener.orchestration.scenarios;

import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.engine.RunReport;
import com.manoj.urlshortener.orchestration.metrics.RunMetrics;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Everything a finished scenario produced: the report, its audit trail, its metrics and its files. */
public record ScenarioResult(String name, String title, String shows, RunReport report, List<AuditEvent> events,
		RunMetrics metrics, Map<String, String> workspaceFiles) {

	public ScenarioResult {
		Objects.requireNonNull(name, "name must not be null");
		Objects.requireNonNull(title, "title must not be null");
		Objects.requireNonNull(shows, "shows must not be null");
		Objects.requireNonNull(report, "report must not be null");
		Objects.requireNonNull(metrics, "metrics must not be null");
		events = events == null ? List.of() : List.copyOf(events);
		workspaceFiles = workspaceFiles == null ? Map.of()
				: Collections.unmodifiableMap(new LinkedHashMap<>(new TreeMap<>(workspaceFiles)));
	}
}
