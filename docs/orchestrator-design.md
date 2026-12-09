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

## 6. Run state and agent contract

- **`WorkflowRun`** holds the workflow definition and one `NodeState` per node. Every change goes
  through `NodeStateMachine.requireAllowed`, so an illegal move is impossible rather than merely
  unlikely.
- **Thread safety:** every method on `WorkflowRun` is synchronized, because parallel branches finish on
  different threads and two joins must not both see themselves as ready.
- **`readyNodes()`** is a read-only query: nodes that are `PENDING` with every predecessor `SUCCEEDED`.
- **`claimReadyNodes()`** atomically finds the ready nodes and moves them to `READY`, so concurrent
  callers get disjoint sets and each node is dispatched exactly once.
- **Agent contract:** `Agent.execute(AgentInput)` returns an `AgentResult` (output artifacts plus a
  rationale). Agents never touch run state; only the engine does, so autonomy has a single chokepoint.

## 7. Execution engine (planned)

- **Who changes state:** the node executor makes a node's own lifecycle transitions (`READY` to
  `RUNNING`, `RETRYING`, `SUCCEEDED`, `FAILED`). The coordinator makes decisions that span nodes:
  which nodes to dispatch, `SKIPPED` for dependents of a failed node, and `ROLLED_BACK`. This is safe
  because `WorkflowRun` is synchronized and rejects illegal moves. Trade-off: state changes come from
  two places, but each place only touches what it owns.
- **Scheduling:** one coordinator thread decides what runs next. Worker threads only run agents and
  report completion to a queue. Why: scheduling decisions happen in one place, which is easier to test
  and reason about. Trade-off: the coordinator is a single point of throughput, which is fine at this
  scale.
- **Gates:** an entry gate is checked before a node moves to `RUNNING`, and an exit gate after the agent
  returns, before `SUCCEEDED`. A failed exit gate counts as a failed attempt. A failed entry gate (or an
  entry gate that throws) moves the node `READY` to `SKIPPED`: the agent never ran, so there is nothing
  to roll back. Trade-off: the run report must show "skipped by gate" distinctly from an intentional
  skip.
- **Retries:** attempts follow the node's `RetryPolicy` (`RUNNING` to `RETRYING` to `RUNNING`), with the
  backoff wait between attempts and never after the last one. Trade-off: the wait blocks that node's
  worker thread.
- **Fallback:** when retries are exhausted and a fallback agent is configured, it gets exactly one extra
  attempt with no backoff. If that fails, the node goes to `FAILED`. Fallback use is recorded.
- **Failure handling:** a `FAILED` node's workspace changes are restored from a snapshot (`FAILED` to
  `ROLLED_BACK`), its dependents are `SKIPPED`, independent branches finish, and the run ends as failed.
- **Run-level rollback:** if a human rejects the release, succeeded nodes are rolled back in reverse
  topological order (`SUCCEEDED` to `ROLLED_BACK`).
- **Safe-stop is cooperative:** a kill switch, plus a circuit breaker that trips after N consecutive
  failures, sets a stop flag. Each executor checks the flag before every attempt and moves its own node
  to `SAFE_STOPPED`; the coordinator moves only nodes it has not dispatched yet and stops dispatching.
  Nodes that already succeeded keep their state. Why: if the coordinator forced a running node to
  `SAFE_STOPPED`, the executor's later move to `SUCCEEDED` would be an illegal transition. Trade-off: an
  agent call already in progress is not interrupted, it finishes first.
- **Approvals:** no thread blocks while waiting. The decision arrives as an event: approve moves the
  node to `RUNNING`, reject moves it to `FAILED`, and changes-requested moves it back to `PENDING` with
  the feedback as an artifact (the re-plan path). Open point: an approved node arrives in `RUNNING`, not
  `READY`, so the executor will need to accept either starting state when approvals are added.
- **Audit:** the engine reports every transition and decision to an `AuditSink` interface. It is
  implemented after the engine, in memory first, so the engine can be built and tested without it.

## 8. Node executor behavior

The executor runs one node from `READY` to a final state. It is single-threaded and uses an injected
sleeper, clock and stop flag, so every path is testable without real waiting.

| Situation | Transitions | Outcome |
|---|---|---|
| Stop requested before starting | `READY` to `SAFE_STOPPED` | `SAFE_STOPPED`, agent never called |
| Entry gate fails or throws | `READY` to `SKIPPED` | `SKIPPED`, agent never called, reason recorded |
| Attempt succeeds and exit gate passes | `RUNNING` to `SUCCEEDED` | `SUCCEEDED` |
| Attempt throws or exit gate fails, attempts remain | `RUNNING` to `RETRYING`, wait, `RETRYING` to `RUNNING` | next attempt |
| Primary attempts exhausted, fallback exists | `RUNNING` to `RETRYING` to `RUNNING` | one fallback attempt, no wait |
| Final attempt fails (no fallback, or fallback failed) | `RUNNING` to `FAILED` | `FAILED` |
| Stop requested between attempts | `RUNNING` or `RETRYING` to `SAFE_STOPPED` | `SAFE_STOPPED`, no further attempts |
| Interrupted during the backoff wait | `RETRYING` to `FAILED` | `FAILED`, reason "interrupted", interrupt flag restored |

Every attempt is recorded (attempt number, agent name, whether it was the fallback, result, failure
reason, start and end time), so the audit trail can show exactly what was tried and why it ended.
Only `RuntimeException` counts as an agent failure; JVM errors propagate.

## 9. Status

- Done: workflow model (`NodeState`, `RetryPolicy`, `WorkflowNode`, `WorkflowDefinition` with cycle
  detection, `Artifact` with verified content hash), the node state machine with enforced transitions,
  `WorkflowRun` (live run state with atomic claiming) and the agent contract.
- In progress: node executor (code generated, review and tests).
- Planned: coordinator (parallel dispatch, joins, skipping dependents of failed nodes), approval
  service, policy engine, audit log, metrics, re-plan, agents, and the three scenarios.

## 10. Limitations so far

- State is in-memory, so runs don't survive a restart.
- The audit hash chain detects tampering but does not sign entries.
- Stub agents are deterministic fixtures, not evidence of LLM output quality.
- Approvals have no timeout yet, so a run can wait indefinitely for a human.
- Agent calls have no timeout, and safe-stop does not interrupt a running agent, so one hung agent can
  hold a worker thread until it returns.
- Failure reasons come from exception messages and are recorded as-is, so the secret scan must cover
  audit data, not just agent output.
