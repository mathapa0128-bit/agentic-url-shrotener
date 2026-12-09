# Orchestrator Design

## 1. Purpose

The orchestrator turns a requirement into a reviewable engineering outcome by running the SDLC as a
stateful dependency graph (requirements, design, implementation, testing, documentation, release
readiness). Agents execute the work; humans own approvals and final quality. The URL shortener in this
repository is the system the agents operate on.

## 2. Principles

- **Controlled autonomy.** Agents act only inside defined boundaries: they write only inside a designated
  workspace, and every write passes the policy engine first.
- **Humans approve high-impact steps.** Design sign-off, schema changes, and release require an explicit
  approval.
- **Nothing happens silently.** Every state transition and agent decision is recorded in the audit log.
- **Failure is bounded.** Retries are capped, failures can fall back or roll back, and a safe-stop halts
  new work.

## 3. Key decisions

| Area          | Decision                                                                                                                                                                            | Why                                                                                           | Trade-off                                                         |
|---------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------|-------------------------------------------------------------------|
| Location      | Package `com.manoj.urlshortener.orchestration` with sub-packages `model`, `engine`, `agent`, `policy`, `approval`, `audit`, `metrics`, `api`                                        | Package-by-feature keeps the orchestrator separable from the shortener                        | Same deployable as the shortener, so it can't scale independently |
| Model         | `model` package is plain Java with no Spring dependencies                                                                                                                           | Trivially unit-testable, and the graph rules can't depend on framework behavior               | Slightly more wiring code in the engine                           |
| State storage | In-memory repositories behind interfaces                                                                                                                                            | Keeps the prototype runnable with no extra infrastructure; interfaces allow a database later  | A restart loses in-flight runs. Production would use Postgres     |
| Concurrency   | Bounded `ExecutorService`, parallel branches synchronized at join nodes                                                                                                             | Java 17 has no virtual threads; a bound prevents unbounded thread growth                      | Fixed pool size needs tuning                                      |
| Agents        | `Agent` interface with deterministic stub agents by default, plus one real LLM-backed agent (requirements/ambiguity) selected by a config property                                  | Stubs make tests and demos reproducible offline; one real agent shows genuine agent execution | Stub output is canned, so it doesn't prove LLM quality            |
| Approvals     | A node needing approval enters `AWAITING_APPROVAL` until a REST call approves, rejects, or requests changes                                                                         | Makes the human checkpoint explicit and auditable                                             | Runs can stall indefinitely without a timeout policy              |
| Policy        | A `PolicyEngine` with pluggable rules (no secrets in output, writes confined to the workspace, protected paths need approval, dependency allowlist)                                 | Governance is enforced in code, not by convention                                             | Rules are only as good as the patterns they check                 |
| Audit         | Append-only events where each event hashes the previous one, exportable as JSON per run                                                                                             | Tamper-evident trail, and the exports are the evidence for the three scenarios                | Hash chain proves integrity, not authenticity (no signing)        |
| Metrics       | Micrometer: success rate, retry count, rollback count, MTTR, end-to-end latency, per-node duration                                                                                  | Directly covers the reliability metrics in the brief                                          | In-process metrics are lost on restart unless scraped             |
| Re-plan       | Artifacts are content-hashed. When an upstream artifact's hash changes, downstream nodes are invalidated and re-run, and approvals are re-requested where the change is high-impact | Re-execution is explicit and traceable                                                        | Over-invalidation can redo work that didn't need redoing          |

## 4. Planned workflow graph

```
Requirements -> Ambiguity Gate -> Design -> [Human Approval]
   -> { Impl: API | Impl: Persistence | Impl: Analytics }   (parallel)
   -> Join -> { Unit Tests | Integration Tests | Docs | Security Scan }   (parallel)
   -> Join -> Release Readiness -> [Human Approval] -> Done
```

Each node has an entry gate and an exit gate. A node runs only when all its dependencies have succeeded
and its entry gate passes, and it counts as done only when its exit gate passes.

## 5. Node state machine

States: `PENDING`, `READY`, `RUNNING`, `AWAITING_APPROVAL`, `SUCCEEDED`, `FAILED`, `RETRYING`,
`ROLLED_BACK`, `SKIPPED`, `SAFE_STOPPED`.

| From                | Allowed to                                                                               |
|---------------------|------------------------------------------------------------------------------------------|
| `PENDING`           | `READY`, `SKIPPED`, `SAFE_STOPPED`                                                       |
| `READY`             | `RUNNING`, `AWAITING_APPROVAL`, `SKIPPED`, `SAFE_STOPPED`                                |
| `AWAITING_APPROVAL` | `RUNNING` (approved), `FAILED` (rejected), `PENDING` (changes requested), `SAFE_STOPPED` |
| `RUNNING`           | `SUCCEEDED`, `FAILED`, `RETRYING`, `SAFE_STOPPED`                                        |
| `RETRYING`          | `RUNNING`, `FAILED`, `SAFE_STOPPED`                                                      |
| `FAILED`            | `ROLLED_BACK`, `SAFE_STOPPED`                                                            |
| `SUCCEEDED`         | `PENDING` (upstream changed, re-plan), `ROLLED_BACK`                                     |
| `ROLLED_BACK`       | `PENDING` (re-plan)                                                                      |
| `SKIPPED`           | `PENDING` (re-plan)                                                                      |
| `SAFE_STOPPED`      | none (terminal; resuming starts a new run)                                               |

**Key rule:** a finished node can never go straight back to `RUNNING`. It must pass through `PENDING`,
which is the re-plan path, so every re-execution is an explicit, auditable event.

## 6. Run state and agent contract (next)

- **`WorkflowRun`** holds the workflow definition and one `NodeState` per node. Every change goes
  through `NodeStateMachine.requireAllowed`, so an illegal move is impossible rather than merely
  unlikely.
- **Thread safety:** all state changes go through one synchronized method, because parallel branches
  finish on different threads and two joins must not both see themselves as ready.
- **`readyNodes()`** returns nodes that are `PENDING` with every predecessor `SUCCEEDED`. This is the
  entry-gate basis, and join synchronization falls out of it naturally.
- **Agent contract:** `Agent.execute(AgentInput)` returns an `AgentResult` (output artifacts plus a
  rationale). Agents never touch run state; only the engine does, so autonomy has a single chokepoint.

## 7. Status

- Done: workflow model (`NodeState`, `RetryPolicy`, `WorkflowNode`, `WorkflowDefinition` with cycle
  detection, `Artifact` with verified content hash) and the node state machine with enforced
  transitions.
- In progress: `WorkflowRun` (live run state) and the agent contract.
- Planned: execution engine (parallel branches, joins, retries, fallback, rollback, safe-stop), approval
  service, policy engine, audit log, metrics, re-plan, agents, and the three scenarios.

## 8. Limitations so far

- State is in-memory, so runs don't survive a restart.
- The audit hash chain detects tampering but does not sign entries.
- Stub agents are deterministic fixtures, not evidence of LLM output quality.