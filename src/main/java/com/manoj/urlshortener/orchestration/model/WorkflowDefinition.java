package com.manoj.urlshortener.orchestration.model;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * An immutable, validated directed-acyclic graph of {@link WorkflowNode}s. Construction
 * fails fast with {@link InvalidWorkflowException} if node ids are duplicated, a node
 * depends on an unknown id, or the dependency graph contains a cycle.
 */
public final class WorkflowDefinition {

	private final Map<String, WorkflowNode> nodesById;
	private final Map<String, Set<String>> successorsById;
	private final List<String> topologicalOrder;

	public WorkflowDefinition(List<WorkflowNode> nodes) {
		if (nodes == null) {
			throw new IllegalArgumentException("nodes must not be null");
		}

		Map<String, WorkflowNode> byId = new LinkedHashMap<>();
		for (WorkflowNode node : nodes) {
			if (byId.putIfAbsent(node.id(), node) != null) {
				throw new InvalidWorkflowException("Duplicate node id: " + node.id());
			}
		}

		for (WorkflowNode node : byId.values()) {
			for (String dependencyId : node.dependsOn()) {
				if (!byId.containsKey(dependencyId)) {
					throw new InvalidWorkflowException(
							"Node '" + node.id() + "' depends on unknown node '" + dependencyId + "'");
				}
			}
		}

		Map<String, Set<String>> successors = new LinkedHashMap<>();
		for (String id : byId.keySet()) {
			successors.put(id, new LinkedHashSet<>());
		}
		for (WorkflowNode node : byId.values()) {
			for (String dependencyId : node.dependsOn()) {
				successors.get(dependencyId).add(node.id());
			}
		}

		this.nodesById = Collections.unmodifiableMap(byId);
		this.successorsById = Collections.unmodifiableMap(successors);
		this.topologicalOrder = Collections.unmodifiableList(computeTopologicalOrder(byId, successors));
	}

	private static List<String> computeTopologicalOrder(Map<String, WorkflowNode> byId,
			Map<String, Set<String>> successors) {
		Map<String, Integer> inDegree = new HashMap<>();
		for (WorkflowNode node : byId.values()) {
			inDegree.put(node.id(), node.dependsOn().size());
		}

		// TreeSet gives a deterministic processing order among nodes that are
		// simultaneously ready, independent of input/iteration order.
		Set<String> ready = new TreeSet<>();
		inDegree.forEach((id, degree) -> {
			if (degree == 0) {
				ready.add(id);
			}
		});

		Deque<String> queue = new ArrayDeque<>(ready);
		List<String> order = new java.util.ArrayList<>(byId.size());

		while (!queue.isEmpty()) {
			String current = pollSmallest(queue);
			order.add(current);
			for (String successor : successors.get(current)) {
				int remaining = inDegree.merge(successor, -1, Integer::sum);
				if (remaining == 0) {
					queue.add(successor);
				}
			}
		}

		if (order.size() != byId.size()) {
			throw new InvalidWorkflowException("Workflow contains a cycle");
		}

		return order;
	}

	/**
	 * Removes and returns the lexicographically smallest id currently in the queue, to
	 * keep the resulting topological order deterministic.
	 */
	private static String pollSmallest(Deque<String> queue) {
		String smallest = Collections.min(queue);
		queue.remove(smallest);
		return smallest;
	}

	public List<String> topologicalOrder() {
		return topologicalOrder;
	}

	public Optional<WorkflowNode> node(String nodeId) {
		return Optional.ofNullable(nodesById.get(nodeId));
	}

	/**
	 * Direct dependencies of {@code nodeId}: the nodes that must complete before it can run.
	 */
	public Set<String> predecessors(String nodeId) {
		WorkflowNode node = requireNode(nodeId);
		return node.dependsOn();
	}

	/**
	 * Direct dependents of {@code nodeId}: the nodes whose {@code dependsOn} includes it.
	 */
	public Set<String> successors(String nodeId) {
		requireNode(nodeId);
		return Collections.unmodifiableSet(successorsById.get(nodeId));
	}

	private WorkflowNode requireNode(String nodeId) {
		WorkflowNode node = nodesById.get(nodeId);
		if (node == null) {
			throw new IllegalArgumentException("Unknown node id: " + nodeId);
		}
		return node;
	}
}
