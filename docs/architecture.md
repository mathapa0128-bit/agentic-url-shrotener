# Architecture overview

## 1. What this is

An orchestration layer that runs a software-delivery workflow (plan, design, code, test, review, deploy) as a
graph of agent steps, and keeps every run **bounded, gated, reversible and explainable**. The URL shortener in
this repository is the system the agents work on; the orchestrator lives in its own package,
`com.manoj.urlshortener.orchestration`, and does not depend on the shortener.

The agents are deterministic stubs, so every run is repeatable and testable offline. What the prototype proves is
the control layer around the agents: what it lets them do, what it stops them doing, and what it records. It says
nothing about how well a real model would write code.

## 2. Components

```mermaid
flowchart LR
  subgraph Definition
    WD[WorkflowDefinition<br/>nodes + dependencies]
  end
  subgraph Engine
    C[WorkflowCoordinator<br/>event loop, worker pool]
    R[WorkflowRun<br/>node state machine]
    X[NodeExecutor<br/>gates, retry, fallback]
    CB[Circuit breaker<br/>and kill switch]
  end
  subgraph Agents
    A[Agent<br/>stubs, flaky wrapper,<br/>model-backed seam]
  end
  subgraph Safety
    W[Workspace<br/>per-node staging]
    P[PolicyEngine<br/>deny / approve / allow]
    AB[ApprovalBoard]
    UB[ArtifactUpdateBoard]
  end
  subgraph Evidence
    L[Audit log<br/>hash chain]
    M[MetricsCalculator]
  end
  H((Human or REST))
  WD --> C
  C --> R
  C --> X --> A
  C --> CB
  A -- writes --> P --> W
  P -- needs approval --> AB
  C -- node approval --> AB
  H -- decides --> AB
  H -- changed input --> UB --> C
  C --> L
  P --> L
  AB --> L
  L --> M
```

| Component | Responsibility |
|---|---|
| `WorkflowDefinition`, `WorkflowNode` | The graph: each node names its agent, dependencies, whether it needs approval, a retry policy and an optional fallback agent. Cycles and unknown dependencies are refused at construction. |
| `WorkflowRun`, `NodeStateMachine` | One state per node. Every change goes through a table of allowed moves, so an illegal move is impossible. A finished node can only re-run by going back through `PENDING`. |
| `WorkflowCoordinator` | One event-loop thread decides what runs next; a bounded worker pool runs the nodes. It reacts to node completions, human decisions and changed inputs. |
| `NodeExecutor` | Runs one node: entry gate, attempts with backoff, one fallback attempt, exit gate. |
| `Agent` | The only contract agents implement. Agents never touch run state. |
| `Workspace`, `NodeWorkspaceSession` | A shared set of files. Each node attempt works on a private staged copy that is published only if the node succeeds. |
| `PolicyEngine` and rules | Checks every file write before it lands: safe path, allowed area, no secrets, dependency allowlist, protected paths. |
| `ApprovalBoard` | The single place humans act. Holds pending requests; decisions return to the engine as events. |
| `ArtifactUpdateBoard` | Accepts a changed input artifact for a running workflow. |
| `AuditLog` | Append-only events, each carrying the hash of the one before it. |
| `MetricsCalculator` | Reliability numbers computed only from the run report and the audit events. |

## 3. How a run flows

1. The caller starts a run with a workflow definition and initial artifacts (for example the requirement).
2. The coordinator claims every node whose dependencies have all succeeded. Claiming is atomic, so a node is
   dispatched exactly once even when several branches finish together.
3. For each claimed node the coordinator opens a staged workspace and hands the agent its inputs: the artifacts
   produced by its predecessors plus the initial artifacts.
4. The executor checks the entry gate, runs the agent, checks the exit gate. A failed attempt is retried with
   backoff; when attempts run out, a fallback agent gets one more try.
5. Every write the agent makes goes through the policy engine. Allowed writes land in the staged copy. A write to a
   protected path waits for a human. A denied write fails the attempt.
6. If the node succeeds, its staged changes are published to the shared workspace in one step and its artifacts
   become inputs for the nodes that depend on it. If it fails, the staged copy is dropped, so nothing it did is ever
   visible, and its dependents are skipped. Independent branches carry on.
7. At each step the engine appends an audit event. When the run ends, the report carries the head hash of the chain.
8. Metrics are computed from the report and the audit events, and the chain is re-verified against the head hash.

## 4. Controls, and where each one lives

| Concern | Mechanism | Where it is shown |
|---|---|---|
| Decomposition | A requirement becomes a dependency graph of single-purpose agent steps. | All three scenarios |
| Parallel work | Independent nodes run on the worker pool and meet at join nodes. | Brownfield: docs runs beside code, test and review |
| Gates | Entry gates (skip a node that should not run) and exit gates (reject a result). | Engine tests |
| Retry | Bounded attempts with backoff inside one node. | Greenfield: the coder fails once, then succeeds |
| Fallback | One extra attempt by a different agent after retries run out. | Brownfield: the careful coder takes over |
| Rollback | A failed attempt's staged changes are dropped, never published. A failed node ends `ROLLED_BACK`. | Brownfield: the regression never reaches the workspace |
| Policy guardrails | Deny beats require-approval beats allow; unknown cases fail closed. | Every scenario: writes to `deploy/` need approval |
| Human approval, node level | A node can wait for a person before it runs: approve, reject, or request changes with a comment. No thread is held while waiting. | Ambiguous: change request, then approval |
| Human approval, change level | A single policy-flagged write waits for a person while the node holds its worker thread for a bounded time. | All scenarios: the release write |
| Dynamic re-plan | A changed input resets the work that used the old version and redoes it in order. Refusals are recorded. | Ambiguous: requirement clarified mid-run |
| Safe stop | A kill switch and a circuit breaker (N consecutive failures) stop new work cooperatively. | Engine tests |
| Context lineage | Artifacts carry id, version, producer and content hash. Re-plan events record the old and new hash. | Audit events in `docs/scenarios/` |
| Observability | Every transition, outcome, policy decision, approval and re-plan is an audit event. | `docs/scenarios/*-audit.json` |
| Reliability metrics | Success rate, first-attempt success, retries, fallbacks, rollbacks, re-plans, approvals and waits, mean time to recover, duration. | `docs/scenarios/*-metrics.json` |

## 5. Design decisions and trade-offs

| Decision | Why | What it costs |
|---|---|---|
| Orchestrator is plain Java; only the REST controller and one config class use Spring | The graph rules and state machine are easy to test and cannot depend on framework behaviour. | A little more wiring code. |
| One coordinator thread with an event loop, workers do the node work | Decisions that span nodes happen in one place; approvals and re-plans arrive as events, so waiting costs no thread. | Bookkeeping that runs right after a node ends still relies on thread-safe run state. |
| Staged workspace per node, publish all or nothing | Rolling back one node cannot disturb a parallel branch, which a whole-workspace restore could not guarantee. | A node starts from the latest shared files, so two nodes that edit the same file conflict and one fails. |
| Policy engine sits between agent and workspace | Governance is enforced in code on every write, not requested in a prompt. | Rules are only as good as the patterns they check. |
| Agent output is treated as untrusted text | Model output reaches files only through the policy engine, and is cut to a maximum length. | Legitimate large output is truncated. |
| Hash-chained audit with a head hash in the report | Tampering with or dropping an event is detectable, and metrics can be recomputed from the saved trail. | Proves integrity, not authenticity: there is no signing. |
| Metrics derived from the audit trail, not live counters | One source of truth; anyone can recompute the numbers from a saved run. | Metrics exist only after, or during, a run's events. |
| Re-plan treats every node that ran as a consumer of the changed input | Nodes do not declare what they read, so this is the safe choice. | It can redo work that did not need redoing. |
| Change-level approval holds a worker thread for a bounded wait | The agent's write call needs an answer before it can continue. | Many simultaneous waits could starve a small pool; a timeout fails the write closed. |
| Deterministic stub agents and a stepping test clock | Runs and tests are repeatable and need no network or key. | The scenarios cannot say anything about real model quality. |

## 6. Trust boundaries

- **Agents are untrusted.** They can only return results and write files through the policy-checked workspace. They
  cannot change run state, approve themselves, or write outside the allowed paths.
- **Human comments are data.** A reviewer's comment is stored as written, length-limited, and passed to the next
  agent as an artifact, never interpreted as an instruction by the engine.
- **The approval endpoints** accept an optional shared token, compared in constant time. The decider's name is
  self-reported and recorded as such.
- **Failure of the evidence path fails closed.** If the audit log cannot record a policy decision, the write is denied.

## 7. Limitations, and what production would need

Stated plainly, since the scenarios cannot show them:

- **Agents are stubs.** The model-backed agent exists behind an interface and is tested with a fake client; no real
  model is called and no API key is used.
- **State is in memory.** The audit log, workspace, approval board and run state are lost on restart, and a run
  cannot be resumed. Production would store runs and audit events in a database behind the existing interfaces.
- **No run registry, so no start or inspect endpoints.** Workflows are started from code. The REST layer exposes
  approvals only; metrics and changed-input submission are code-only until runs can be looked up by id.
- **No authentication of people.** An approval records whatever name the caller gives. Production needs real
  identity and authorisation (who may approve what).
- **Audit is tamper-evident, not signed.** An attacker who can rewrite the whole chain and the stored head hash
  would not be detected.
- **Rollback is per node.** A rejected release does not undo nodes that already succeeded (run-level rollback is
  designed but not built). A re-run node's earlier workspace files are not cleaned up.
- **Change requests steer, they do not rewind.** Approval happens before a node runs, so a reviewer's comment goes
  to the node's input; it does not send the run back to redo earlier steps.
- **Timings in saved scenario output come from a stepping test clock**, not wall time.
- **One process.** The orchestrator shares a deployable with the shortener and cannot scale on its own.

See [orchestrator-design.md](orchestrator-design.md) for the detail behind each part, and
[scenarios.md](scenarios.md) for the three worked scenarios.
