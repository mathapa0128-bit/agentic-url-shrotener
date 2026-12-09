package com.manoj.urlshortener.orchestration.replan;

import com.manoj.urlshortener.orchestration.model.Artifact;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Where a person (or another system) hands a running workflow a changed input artifact, for example
 * when a requirement changes halfway through. The coordinator binds a run when it starts and
 * receives a wake-up for each submission; it decides what the change means. Submissions are only
 * accepted while the run is active, and a run closes its binding only when nothing is waiting, so an
 * accepted update is never silently dropped.
 */
public final class ArtifactUpdateBoard {

	private static final class Binding {

		private final Deque<Artifact> pending = new ArrayDeque<>();
		private final Runnable wake;

		private Binding(Runnable wake) {
			this.wake = wake;
		}
	}

	private final Map<String, Binding> bindings = new HashMap<>();

	/** Called by the coordinator. {@code wake} must be cheap and non-blocking. */
	public void bind(String runId, Runnable wake) {
		Objects.requireNonNull(wake, "wake must not be null");
		synchronized (this) {
			if (bindings.containsKey(runId)) {
				throw new IllegalStateException("run '" + runId + "' is already bound");
			}
			bindings.put(runId, new Binding(wake));
		}
	}

	/**
	 * Offers a changed artifact to a running workflow.
	 *
	 * @return true if the run was active and took it (what the run then does is recorded in its
	 *         audit trail); false if there is no such active run
	 */
	public boolean submit(String runId, Artifact artifact) {
		Objects.requireNonNull(artifact, "artifact must not be null");
		Binding binding;
		synchronized (this) {
			binding = bindings.get(runId);
			if (binding == null) {
				return false;
			}
			binding.pending.add(artifact);
		}
		binding.wake.run();
		return true;
	}

	/** Called by the coordinator: everything submitted so far, oldest first. */
	public synchronized List<Artifact> drain(String runId) {
		Binding binding = bindings.get(runId);
		if (binding == null) {
			return List.of();
		}
		List<Artifact> drained = new ArrayList<>(binding.pending);
		binding.pending.clear();
		return drained;
	}

	/** Unbinds the run if nothing is waiting. Returns false, staying bound, if an update is pending. */
	public synchronized boolean closeIfEmpty(String runId) {
		Binding binding = bindings.get(runId);
		if (binding == null) {
			return true;
		}
		if (!binding.pending.isEmpty()) {
			return false;
		}
		bindings.remove(runId);
		return true;
	}

	/** Unbinds the run unconditionally (used when a run ends abnormally). */
	public synchronized void unbind(String runId) {
		bindings.remove(runId);
	}
}
