package com.manoj.urlshortener.orchestration.workspace;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The difference between two sets of files: files to create or overwrite ({@code upserts})
 * and files to remove ({@code deletes}). This is what a node publishes when it succeeds.
 */
public record WorkspaceChanges(Map<String, String> upserts, Set<String> deletes) {

	public WorkspaceChanges {
		upserts = upserts == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(upserts));
		deletes = deletes == null ? Set.of() : Collections.unmodifiableSet(new TreeSet<>(deletes));
	}

	/** What must be done to {@code before} to make it equal to {@code after}. */
	public static WorkspaceChanges diff(Map<String, String> before, Map<String, String> after) {
		Map<String, String> upserts = new TreeMap<>();
		for (Map.Entry<String, String> entry : after.entrySet()) {
			if (!entry.getValue().equals(before.get(entry.getKey()))) {
				upserts.put(entry.getKey(), entry.getValue());
			}
		}
		Set<String> deletes = new TreeSet<>();
		for (String path : before.keySet()) {
			if (!after.containsKey(path)) {
				deletes.add(path);
			}
		}
		return new WorkspaceChanges(upserts, deletes);
	}

	public boolean isEmpty() {
		return upserts.isEmpty() && deletes.isEmpty();
	}

	/** Every path this change touches, in sorted order. */
	public Set<String> touchedPaths() {
		Set<String> paths = new TreeSet<>(upserts.keySet());
		paths.addAll(deletes);
		return paths;
	}
}
