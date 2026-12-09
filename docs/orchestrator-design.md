Location: package com.manoj.urlshortener.orchestration, with sub-packages model, engine, agent, policy, approval, audit,
metrics, api. The model package is pure Java with no Spring dependencies, so it's trivially unit-testable.
State storage: in-memory repositories behind interfaces. The audit log is hash-chained and exported to JSON per run,
which becomes your evidence for the three scenarios. Trade-off to document: a restart loses in-flight runs, and
production would use Postgres.
Concurrency: a bounded ExecutorService (Java 17, so no virtual threads), with parallel branches synchronized at join
nodes.
Agents: an Agent interface with deterministic stub agents as the default, plus at least one real LLM-backed agent (the
requirements/ambiguity agent), selected by a config property.
Human approval: a node enters AWAITING_APPROVAL and waits for a REST call (approve, reject, request changes). Approval
is required for design sign-off, schema changes, and release.
Autonomy boundary: agents may only write inside a designated workspace, and every write passes the policy engine first.