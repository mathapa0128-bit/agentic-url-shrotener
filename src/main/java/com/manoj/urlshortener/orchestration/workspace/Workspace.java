package com.manoj.urlshortener.orchestration.workspace;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The in-memory set of files the agents of one run produce and change. It is the unit that
 * snapshots and rollbacks apply to: {@link #snapshot} captures every file, and
 * {@link #rollbackTo} puts the workspace back exactly as it was, including removing files
 * created since. All methods are synchronized, so parallel branches can share one workspace.
 *
 * <p>Paths are relative, use {@code /}, and may contain only letters, digits, {@code . _ -}
 * in each segment; {@code .} and {@code ..} segments, absolute paths and backslashes are
 * rejected so a path can never point outside the workspace. Size limits stop a runaway agent
 * from filling memory.
 */
public final class Workspace {

	private static final Pattern SEGMENT = Pattern.compile("^[A-Za-z0-9._-]{1,100}$");
	private static final int MAX_PATH_LENGTH = 200;

	private final int maxFiles;
	private final int maxFileChars;
	private final Map<String, String> files = new TreeMap<>();
	private final Map<String, WorkspaceSnapshot> snapshots = new LinkedHashMap<>();
	private int nextSnapshotNumber = 1;

	public Workspace(int maxFiles, int maxFileChars) {
		if (maxFiles < 1) {
			throw new IllegalArgumentException("maxFiles must be >= 1, was " + maxFiles);
		}
		if (maxFileChars < 1) {
			throw new IllegalArgumentException("maxFileChars must be >= 1, was " + maxFileChars);
		}
		this.maxFiles = maxFiles;
		this.maxFileChars = maxFileChars;
	}

	/** An independent workspace with the same limits and files, and no snapshots. */
	public synchronized Workspace copy() {
		Workspace copy = new Workspace(maxFiles, maxFileChars);
		copy.files.putAll(files);
		return copy;
	}

	/** Makes the files exactly {@code newFiles}; used to reset a staging copy before an attempt. */
	public synchronized void replaceAll(Map<String, String> newFiles) {
		Objects.requireNonNull(newFiles, "newFiles must not be null");
		files.clear();
		files.putAll(newFiles);
	}

	/**
	 * Publishes {@code changes} made by a node that started from {@code baseline}. All or
	 * nothing: if any touched file is not exactly as it was in the baseline (another node changed
	 * it), or the result would exceed a limit, a {@link WorkspaceConflictException} is thrown and
	 * nothing is applied.
	 */
	public synchronized void commit(Map<String, String> baseline, WorkspaceChanges changes) {
		Objects.requireNonNull(baseline, "baseline must not be null");
		Objects.requireNonNull(changes, "changes must not be null");
		for (String path : changes.touchedPaths()) {
			if (!Objects.equals(files.get(path), baseline.get(path))) {
				throw new WorkspaceConflictException(
						"'" + path + "' was changed by another node since this node started");
			}
		}
		int count = files.size();
		for (Map.Entry<String, String> entry : changes.upserts().entrySet()) {
			if (entry.getValue().length() > maxFileChars) {
				throw new WorkspaceConflictException("file '" + entry.getKey() + "' exceeds the size limit");
			}
			if (!files.containsKey(entry.getKey())) {
				count++;
			}
		}
		for (String path : changes.deletes()) {
			if (files.containsKey(path)) {
				count--;
			}
		}
		if (count > maxFiles) {
			throw new WorkspaceConflictException("publishing would exceed the limit of " + maxFiles + " files");
		}
		files.putAll(changes.upserts());
		changes.deletes().forEach(files::remove);
	}

	/** Creates or replaces the file at {@code path}. */
	public synchronized void write(String path, String content) {
		requireValidPath(path);
		Objects.requireNonNull(content, "content must not be null");
		if (content.length() > maxFileChars) {
			throw new IllegalStateException(
					"file '" + path + "' has " + content.length() + " characters, the limit is " + maxFileChars);
		}
		if (!files.containsKey(path) && files.size() >= maxFiles) {
			throw new IllegalStateException("workspace already holds the maximum of " + maxFiles + " files");
		}
		files.put(path, content);
	}

	public synchronized Optional<String> read(String path) {
		requireValidPath(path);
		return Optional.ofNullable(files.get(path));
	}

	/** @return true if a file was removed */
	public synchronized boolean delete(String path) {
		requireValidPath(path);
		return files.remove(path) != null;
	}

	public synchronized List<String> paths() {
		return List.copyOf(files.keySet());
	}

	public synchronized Map<String, String> files() {
		return Collections.unmodifiableMap(new TreeMap<>(files));
	}

	/**
	 * A SHA-256 over every path and content, in path order, with length-prefixed fields, so two
	 * workspaces have the same hash only if they hold exactly the same files. Used to notice
	 * that something changed (for example to trigger a re-plan).
	 */
	public synchronized String contentHash() {
		return hashOf(files);
	}

	/** Captures the current files under a new id ({@code snap-1}, {@code snap-2}, ...). */
	public synchronized WorkspaceSnapshot snapshot(String label) {
		String id = "snap-" + nextSnapshotNumber;
		WorkspaceSnapshot snapshot = new WorkspaceSnapshot(id, label, files, hashOf(files));
		nextSnapshotNumber++;
		snapshots.put(id, snapshot);
		return snapshot;
	}

	public synchronized List<WorkspaceSnapshot> snapshots() {
		return new ArrayList<>(snapshots.values());
	}

	public synchronized Optional<WorkspaceSnapshot> findSnapshot(String id) {
		return Optional.ofNullable(snapshots.get(id));
	}

	/**
	 * Replaces the workspace's files with those of the snapshot. Files created after the
	 * snapshot are removed, files changed or deleted are restored. Later snapshots are kept, so
	 * the workspace can be rolled forward or back again.
	 *
	 * @return the content hash after the rollback, which equals the snapshot's hash
	 */
	public synchronized String rollbackTo(String snapshotId) {
		WorkspaceSnapshot snapshot = snapshots.get(snapshotId);
		if (snapshot == null) {
			throw new IllegalArgumentException("Unknown snapshot id: " + snapshotId);
		}
		files.clear();
		files.putAll(snapshot.files());
		return hashOf(files);
	}

	/** True if {@code path} is a safe relative path this workspace would accept. */
	public static boolean isValidPath(String path) {
		if (path == null || path.isEmpty() || path.length() > MAX_PATH_LENGTH) {
			return false;
		}
		for (String segment : path.split("/", -1)) {
			if (segment.equals(".") || segment.equals("..") || !SEGMENT.matcher(segment).matches()) {
				return false;
			}
		}
		return true;
	}

	private static void requireValidPath(String path) {
		if (!isValidPath(path)) {
			throw new IllegalArgumentException("invalid path: " + path);
		}
	}

	private static String hashOf(Map<String, String> content) {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		writeInt(buffer, content.size());
		for (Map.Entry<String, String> entry : new TreeMap<>(content).entrySet()) {
			writeField(buffer, entry.getKey());
			writeField(buffer, entry.getValue());
		}
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(buffer.toByteArray());
			return java.util.HexFormat.of().formatHex(digest);
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 algorithm not available", e);
		}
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
}
