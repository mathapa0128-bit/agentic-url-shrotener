package com.manoj.urlshortener.orchestration.workspace;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * An immutable copy of every file in a {@link Workspace} at one moment, with the content hash
 * the workspace had then. Rolling back to a snapshot restores exactly these files.
 */
public record WorkspaceSnapshot(String id, String label, Map<String, String> files, String contentHash) {

	public WorkspaceSnapshot {
		if (id == null || id.isBlank()) {
			throw new IllegalArgumentException("id must not be blank");
		}
		if (label == null || label.isBlank()) {
			throw new IllegalArgumentException("label must not be blank");
		}
		if (contentHash == null || contentHash.isBlank()) {
			throw new IllegalArgumentException("contentHash must not be blank");
		}
		files = files == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(files));
	}
}
