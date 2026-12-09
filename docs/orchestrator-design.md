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
| Location | Package `com.manoj.urlshortener.orchestration` with sub-packages `model`, `engine`, `agent`, `agents`, `policy`, `workspace`, `approval`, `replan`, `audit`, `metrics`, `scenarios`, `api`, `config` | Package-by-feature keeps the orchestrator separable from the shortener | Same deployable as the shortener, so it can't scale independently |
| Model         | `model` package is plain Java with no Spring dependencies                                                                                                                           | Trivially unit-testable, and the graph rules can't depend on framework behavior               | Slightly more wiring code in the engine                           |
| State storage | In-memory implementations of the audit log, workspace and approval board; the audit log is used through an `AuditSink` interface | Keeps the prototype runnable with no extra infrastructure | A restart loses in-flight runs. Production would use a database behind these seams |
| Concurrency   | Bounded `ExecutorService`, parallel branches synchronized at join nodes                                                                                                             | Java 17 has no virtual threads; a bound prevents unbounded thread growth                      | Fixed pool size needs tuning                                      |
| Agents | `Agent` interface with deterministic stub agents, a failure-injecting wrapper, and a model-backed agent behind a one-method `ModelClient` interface (tested with a fake client; no real model is called) | Stubs make tests and demos reproducible offline; the seam shows where a real model plugs in | Stub output is canned, so it doesn't prove LLM quality, and the model path is not exercised against a real model |
| Approvals | A node needing approval enters `AWAITING_APPROVAL` until a decision arrives (REST or the board): approve, reject, or request changes. Each request has a timeout. | Makes the human checkpoint explicit and auditable | The decider's name is self-reported; a timeout fails the node |
| Policy        | A `PolicyEngine` with pluggable rules (no secrets in output, writes confined to the workspace, protected paths need approval, dependency allowlist)                                 | Governance is enforced in code, not by convention                                             | Rules are only as good as the patterns they check                 |
| Audit         | Append-only events where each event hashes the previous one, exportable as JSON per run                                                                                             | Tamper-evident trail, and the exports are the evidence for the three scenarios                | Hash chain proves integrity, not authenticity (no signing)        |
| Metrics | `MetricsCalculator` derives success rates, retries, fallbacks, rollbacks, re-plans, approval counts and waits, mean time to recover and duration from the run report and audit events | One source of truth; anyone can recompute the numbers from a saved trail | No live export (for example Micrometer) and no endpoint yet; numbers are per run |
| Re-plan | Artifacts are content-hashed. A changed input resets every node that ran, in order; a running node's stale result is discarded; waiting approvals are withdrawn and asked again | Re-execution is explicit and traceable | Nodes don't declare what they read, so work that did not need redoing is redone |

## 4. Workflow graphs

The engine runs any acyclic graph of nodes. Each node has an entry gate and an exit gate: it runs only when all
its dependencies have succeeded and its entry gate passes, and it counts as done only when its exit gate passes.

The graphs actually built and demonstrated are the three scenarios (section 20):

```
greenfield:  plan -> design -> code -> test -> review -> deploy
brownfield:  plan -> design -> { code -> test -> review , docs } -> deploy     (code has a fallback agent)
ambiguous:   plan -> design -> code [approval] -> test -> review -> deploy     (requirement changes mid-run)
```

A larger target graph was sketched at the start: an ambiguity gate after requirements, a design approval,
three parallel implementation nodes, parallel unit and integration tests, docs and a security scan, then
release readiness with a final approval. The engine can express it, but it was not built as a scenario.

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
  callers get disjoint sets and each node is dispatched exactly once. An overload takes a predicate, so
  the coordinator can hold back nodes that are ready but not yet eligible; they stay `PENDING` and are
  offered again on the next call.
- **`skipIfPending(nodeId)`** atomically moves a node to `SKIPPED` only if it is still `PENDING`, and
  says whether it did. Two failing branches that share a descendant therefore cannot both try to skip
  it.
- **Agent contract:** `Agent.execute(AgentInput)` returns an `AgentResult` (output artifacts plus a
  rationale). Agents never touch run state; only the engine does, so autonomy has a single chokepoint.

## 7. Execution engine

Built: who changes state, scheduling, gates, retries, fallback, cascade-skip, safe-stop, per-node workspace
rollback, approvals and audit hooks. Not built: run-level rollback.

- **Who changes state:** the node executor makes a node's own lifecycle transitions (`READY` to
  `RUNNING`, `RETRYING`, `SUCCEEDED`, `FAILED`). The coordinator makes decisions that span nodes:
  which nodes to dispatch, `SKIPPED` for dependents of a failed node, and `ROLLED_BACK`. This is safe
  because `WorkflowRun` is synchronized and rejects illegal moves. Trade-off: state changes come from
  two places, but each place only touches what it owns.
- **Scheduling:** one coordinator thread decides what runs next: it claims ready nodes and hands each
  to a worker. A worker runs one node and, right after the node ends, records its outcome (failure
  counting, circuit breaker, skipping descendants) before signalling completion. Why: a constrained
  pool then sees a tripped breaker before it starts the next queued node. Trade-off: bookkeeping runs
  on several threads, so it relies on the synchronized run state and atomic operations such as
  `skipIfPending`.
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
- **Safe-stop is cooperative:** a kill switch, plus a circuit breaker that trips after N consecutive
  failures, sets a stop flag. Each executor checks the flag before every attempt and moves its own node
  to `SAFE_STOPPED`; the coordinator moves only nodes it has not dispatched yet and stops dispatching.
  Nodes that already succeeded keep their state. Why: if the coordinator forced a running node to
  `SAFE_STOPPED`, the executor's later move to `SUCCEEDED` would be an illegal transition. Trade-off: an
  agent call already in progress is not interrupted, it finishes first.
- **Failure handling:** a `FAILED` node ends `ROLLED_BACK` when the run has a workspace: its staged
  changes were never published, so rollback is recorded as the state change (section 12). Its dependents are
  `SKIPPED`, independent branches finish, and the run ends as failed. Without a workspace a failed node
  stays `FAILED`.
- **Run-level rollback (designed, not built):** if a human rejects the release, succeeded nodes are rolled back in
  reverse topological order (`SUCCEEDED` to `ROLLED_BACK`).
- **Approvals:** implemented (section 14). No thread blocks while waiting; the decision arrives as an
  event. The executor accepts either `READY` or `RUNNING` as its starting state, because an approved
  node arrives already `RUNNING`.
- **Audit:** the engine reports every transition and decision to an `AuditSink` interface; the in-memory
  implementation is wired into `WorkflowRun` and the coordinator (section 11).

## 8. Node executor behavior

The executor runs one node from `READY` to a final state. It is single-threaded and uses an injected
sleeper, clock and stop flag, so every path is testable without real waiting.

| Situation                                             | Transitions                                            | Outcome                                                 |
|-------------------------------------------------------|--------------------------------------------------------|---------------------------------------------------------|
| Stop requested before starting                        | `READY` to `SAFE_STOPPED`                              | `SAFE_STOPPED`, agent never called                      |
| Entry gate fails or throws                            | `READY` to `SKIPPED`                                   | `SKIPPED`, agent never called, reason recorded          |
| Attempt succeeds and exit gate passes                 | `RUNNING` to `SUCCEEDED`                               | `SUCCEEDED`                                             |
| Attempt throws or exit gate fails, attempts remain    | `RUNNING` to `RETRYING`, wait, `RETRYING` to `RUNNING` | next attempt                                            |
| Primary attempts exhausted, fallback exists           | `RUNNING` to `RETRYING` to `RUNNING`                   | one fallback attempt, no wait                           |
| Final attempt fails (no fallback, or fallback failed) | `RUNNING` to `FAILED`                                  | `FAILED`                                                |
| Stop requested between attempts                       | `RUNNING` or `RETRYING` to `SAFE_STOPPED`              | `SAFE_STOPPED`, no further attempts                     |
| Interrupted during the backoff wait                   | `RETRYING` to `FAILED`                                 | `FAILED`, reason "interrupted", interrupt flag restored |

Every attempt is recorded (attempt number, agent name, whether it was the fallback, result, failure
reason, start and end time), so the audit trail can show exactly what was tried and why it ended.
Only `RuntimeException` counts as an agent failure inside the executor; JVM errors propagate to the
coordinator (see section 9).

## 9. Coordinator

- **Entry point:** `WorkflowCoordinator.run(runId, initialArtifacts)` creates a fresh `WorkflowRun`, drives it
  to a final state on the calling thread, and returns a `RunReport` (status, final node states,
  per-node outcomes, produced artifacts), with maps in topological order so saved runs are
  deterministic.
- **Loop:** an event loop claims ready nodes atomically, hands each to the worker pool (one `NodeExecutor`
  per node), and waits for the next event (a node finished, a human decided, a changed input arrived, or a
  wake-up), repeating until nothing is running, waiting or claimable.
- **Bookkeeping on the worker:** right after its node ends, the worker records the outcome, counts
  failures, trips the breaker and skips descendants, then signals completion. Trade-off: this runs on
  several threads, so it depends on atomic operations (`claimReadyNodes`, `skipIfPending`).
- **Completion is always signalled:** the worker signals from a `finally`, and a pool that rejects a
  task is handled by moving that node to `SAFE_STOPPED` and tripping the breaker. Why: one unexpected
  failure would otherwise leave the coordinator waiting forever.
- **Node inputs:** the initial artifacts plus the outputs of the node's direct predecessors. A node is
  claimed only once its predecessors' outcomes are recorded, because a node's state becomes `SUCCEEDED`
  slightly before its outcome is stored and claiming in that gap would hand the next node incomplete
  inputs. Trade-off: a node cannot see its grandparents' outputs unless a predecessor passes them on.
- **Failure containment:** when a node ends `FAILED` or is skipped by its entry gate, every `PENDING`
  descendant is moved to `SKIPPED`. Independent branches keep running.
- **Circuit breaker:** after N consecutive `FAILED` outcomes (any success resets the count) the breaker
  trips. The external kill switch has the same effect. After a stop, nothing new is claimed, in-flight
  nodes finish through the executor's own stop checks, and remaining `PENDING` nodes become
  `SAFE_STOPPED`.
- **Run status, in this precedence:** `SAFE_STOPPED` if any node was stopped, else `FAILED` if any node
  failed, else `SUCCEEDED` if every node succeeded, else `INCOMPLETE` (nodes skipped by a gate or by
  cascade, or left unfinished). A breaker that trips with nothing left to stop reports `FAILED`, and a
  kill switch flipped after everything succeeded still reports `SUCCEEDED`.
- **Unexpected worker errors:** an exception escaping the executor becomes a `FAILED` outcome; the node
  is moved to `FAILED` if the state machine allows it, otherwise to `SAFE_STOPPED`. A JVM `Error` is
  handled the same way (the node is `FAILED`, completion is signalled so the run cannot hang), and the
  `Error` is then rethrown rather than swallowed.
- **Known limits:** artifact ids must be unique across the workflow (the last completion wins on a
  clash), there is no run-level timeout so one hung agent can hold the run open, and the
  consecutive-failure count is approximate when branches fail at the same moment.

## 10. Limitations so far

- State is in-memory, so runs don't survive a restart.
- The audit hash chain detects tampering but does not sign entries.
- The chain alone cannot detect events removed from the end, so the head hash must be saved outside the
  log (the run report carries it) and passed to `verify(runId, expectedHeadHash)`.
- Stub agents are deterministic fixtures, not evidence of LLM output quality (section 19).
- `decidedBy` on an approval is self-reported. The prototype has no authentication, so the audit trail
  records who *said* they decided, not a verified identity.
- A policy-flagged write waiting for approval holds a worker thread until it is answered, times out, or the
  run is stopped (section 16).
- A node rejected or timed out before it ever ran ends `FAILED`, not `ROLLED_BACK`, because it never
  wrote anything.
- Agent calls have no timeout, and safe-stop does not interrupt a running agent, so one hung agent can
  hold a worker thread until it returns.
- Failure reasons come from exception messages and are recorded as-is, so the secret scan must cover
  audit data, not just agent output.
- Rollback is per node. A rejected release does not undo nodes that already succeeded.
- The running application has no registry of runs, so it cannot start a run, report its metrics or accept a
  changed requirement over HTTP; those work through code and the scenarios.
- A change request reaches the node's input when it finally runs. It does not send the run back to redo
  earlier nodes.

## 11. Audit log

- **Event:** sequence number, run id, node id (empty for run-level events), type, actor, details,
  timestamp, previous hash and own hash. Types: run started, node transition, node outcome, approval
  decision, policy decision, run finished.
- **Hash chain per run:** each event's hash covers all its fields plus the previous event's hash. The
  first event of a run links to a fixed all-zero hash. Why per run: each run exports as one
  self-contained file that can be checked on its own.
- **Unambiguous hashing:** every field is length-prefixed before hashing, and details are sorted by key.
  Why: joining fields with a separator character lets two different events produce the same bytes.
- **Appending is serialized:** assigning the sequence number, linking to the previous hash and storing
  the event happen under one lock, so events recorded from parallel workers still form one valid chain.
- **Verification:** `verify` recomputes every hash and link and reports the first bad sequence number.
  It detects an edited, removed, reordered or inserted event in the middle of a run. On its own it
  cannot detect events cut off from the end, so `verify(runId, expectedHeadHash)` also checks that the
  last event is the head hash saved elsewhere, and reports where events are missing or extra.
- **Deterministic details:** `details` are copied into a sorted, unmodifiable map and null keys or
  values are rejected, so the hash, the verification and the JSON export are the same on every JVM run.
  Tests pin two known hashes so the encoding cannot change without a failing test.
- **No signing:** a production system would sign the head hash or anchor it somewhere the engine
  cannot write.
- **Safe run ids:** a run id is limited to letters, digits, `_` and `-` (at most 64 characters),
  because it becomes part of the export file name and must not be able to point outside the export
  folder.
- **Where events come from:** `WorkflowRun.transition` calls a `TransitionListener` while it holds its
  lock, after the state is updated, so the audit order always matches the state order and no legal
  transition happens without an event. The coordinator installs a listener that records a node
  transition event (from and to state), and itself records run started, node outcome (status, attempt
  count, reason) and run finished (final status). Trade-off: the listener runs under the lock, so it
  must stay fast and never call back into the run.
- **Audit failure is contained, not ignored:** the coordinator never lets a sink exception escape into
  the run's lock or a worker, because that could leave a node claimed but never dispatched. Instead the
  first sink failure trips the circuit breaker, so no further node starts without an audit trail and
  pending nodes end `SAFE_STOPPED`. A run whose audit failed reports no head hash, which marks its trail
  as incomplete.
- **Head hash in the report:** `RunReport` carries the run id and the head hash read after the run
  finished event. Saved outside the log, it is what `verify(runId, expectedHeadHash)` compares against
  to catch events cut off from the end. A run with no audit sink has neither.
- **Run ids:** `run(Map)` generates a UUID; `run(runId, Map)` takes one, validated against the same
  pattern as the log, so a bad id is rejected before anything runs.

## 12. Workspace and snapshots

- **Workspace:** the in-memory set of files the agents of one run produce, keyed by relative path. It is
  the unit that snapshots and rollbacks apply to. All methods are synchronized so parallel branches can
  share one workspace.
- **Snapshot:** an immutable copy of every file plus the content hash at that moment, with ids `snap-1`,
  `snap-2`, and so on. Rolling back replaces the files with the snapshot's, so files created since are
  removed and changed or deleted files come back. Later snapshots are kept, so you can roll forward again.
  Why whole-copy snapshots: files are small text, and a full copy makes rollback trivially correct.
- **Content hash:** SHA-256 over every path and content in path order with length-prefixed fields, so
  moving content between files changes the hash. It is what lets a re-plan notice that something changed.
- **Path rules:** relative, `/`-separated, each segment limited to letters, digits, `.`, `_` and `-`;
  `.` and `..` segments, absolute paths and backslashes are rejected, so a path can never point outside
  the workspace. This is the first guardrail; the policy engine adds the rest.
- **Size limits:** a maximum file count and file length stop a runaway agent from filling memory.
  Overwriting an existing file is allowed at the file limit.
- **Node rollback uses staging, not snapshots:** restoring the whole workspace to a snapshot would also
  undo a parallel sibling's good work. So each node gets its own staged copy (`NodeWorkspaceSession`):
  every attempt starts from the latest shared files, the agent writes only to the copy through
  `AgentWorkspace` (policy-checked), and success publishes just the difference. Failure drops the copy, so a
  failed node leaves no trace and retries start clean. Snapshots remain for run-level rollback.
- **Publishing is all or nothing, with conflict detection:** `commit` checks that every touched file is still
  exactly as it was when the node started (and that limits hold) before applying anything. If two parallel
  nodes change the same file, the second to publish gets a conflict, which fails that attempt and is
  retried from the new shared state; if retries run out the node ends `ROLLED_BACK` with the reason
  `workspace conflict`. The exit gate runs before publishing, so a rejected result is never published.
- **Not yet done:** run-level rollback (rolling succeeded nodes back after a human rejects) and an audit
  event for the publish itself; today the audit trail shows the node transitions and policy decisions.

## 13. Policy engine

- **Rules:** each rule looks at one proposed change (a write with content, or a delete) and answers
  allow, deny, or require approval. Standard set, in order: safe path, allowed locations, no secrets,
  dependency allowlist for `pom.xml`, protected paths.
- **Combining:** any deny wins, then any require-approval, otherwise allow. Why deny wins: a protected
  file with a leaked key must not be approvable by a human who never sees the key.
- **Fail closed, twice:** a rule that throws counts as a deny, and a decision that cannot be written to
  the audit log becomes a deny. Why: a policy decision with no audit event is exactly the silent action
  the design forbids.
- **Safe to audit:** a decision names the rule and a reason but never the content that triggered it, so a
  secret found in a write does not end up in the audit export. A test checks this.
- **`GuardedWorkspace`:** the only way agents change the workspace. It asks the engine first and applies
  the change only on allow. Approval-required changes are not applied; the caller gets the decision.
  A workspace limit that stops an allowed change is reported and audited as a deny.
- **Matching ignores case** and a pattern ending in `/` means a directory, so `POM.xml` is still the
  protected `pom.xml`.
- **Limits:** the secret scan is a pattern list (cloud keys, private keys, GitHub tokens, quoted or
  config-file passwords), so it misses anything that does not look like those. The dependency rule
  denies a pom it cannot fully parse instead of guessing.
- **Connected:** agents write only through `AgentWorkspace`, which wraps `GuardedWorkspace` on the node's
  staged copy, and every decision is audited under the node. A change that needs approval is settled by a
  human when approvals are configured (section 16); otherwise the agent just gets the decision back and the
  change is not applied.

## 14. Approvals

A node with `requiresApproval` does not run until a human decides. Nothing blocks a thread while it waits.

- **Flow:** when the node's dependencies are done the coordinator checks its entry gate (a failed gate
  means `SKIPPED` and no human is bothered), moves it to `AWAITING_APPROVAL`, and registers a
  `PendingApproval` on the `ApprovalBoard`. The board is the only thing a person or a REST controller
  talks to: `pending()`, `find()`, `decide()`.
- **Decisions** come back to the coordinator loop as events:
  - `APPROVE`: `AWAITING_APPROVAL` to `RUNNING`, then the node is dispatched with the input it had
    waiting.
  - `REJECT`: the node becomes `FAILED` ("rejected by <who>: <comment>") and dependents are skipped.
  - `REQUEST_CHANGES`: the comment is stored as artifact `feedback-<nodeId>` and the node goes back to
    `PENDING`, so it is claimed again and asked again with the feedback in its input. More than
    `maxChangeRequests` rounds fails the node.
- **Timeout:** each request has a deadline (`ApprovalConfig.timeout`). On expiry the node fails with
  "approval timed out" and the audit log records decision `TIMEOUT` with actor `system`.
- **Races:** `decide()` and the timeout both remove the entry from the board under one lock, and only the
  one that removed it acts. The other sees "nothing pending" (`decide` returns false).
- **Kill switch:** a stop request withdraws every waiting request and moves those nodes to
  `SAFE_STOPPED`.
- **Circuit breaker:** human decisions and timeouts do not count as agent failures, so a rejection does
  not trip the breaker.
- **Audit:** every decision is an `APPROVAL_DECISION` event with the decider as actor and the decision
  and comment as details.
- **Limits:** comment is at most 1000 characters and the name at most 100. The comment is stored as
  written, so it is data, not instructions, and it goes into the next agent's input as an artifact.
  Timeouts use `System.nanoTime`, and the loop polls every 50 ms while anything is waiting.
- A workflow with an approval node and no `ApprovalConfig` is refused at construction.

## 15. Approval API

`ApprovalController` puts the `ApprovalBoard` behind HTTP. The board is a Spring bean
(`OrchestrationConfig`), so the code that starts a run and the controller share one instance.

- `GET /api/v1/approvals` lists what is waiting (run, node, reason, when it was asked).
- `POST /api/v1/approvals/{runId}/{nodeId}/decision` with `{"choice": "APPROVE" | "REJECT" |
  "REQUEST_CHANGES", "decidedBy": "...", "comment": "..."}`. Answers: 204 decided, 404 nothing is
  waiting there (already decided, timed out, or wrong id), 400 invalid body (missing choice or name,
  unknown choice, comment over 1000 characters), 401 wrong token.
- **Token:** if `orchestration.approvals.token` is set, every call needs the same value in
  `X-Approval-Token` (compared in constant time). This is a shared secret, not a login: it keeps
  strangers out but cannot say who is deciding, so `decidedBy` stays self-reported. With no token the
  endpoints are open, which is fine for a local demo and wrong for anything shared.
- The validation rules live in one place (`ApprovalResponse`); the controller only translates its
  `IllegalArgumentException` into a 400.

## 16. Approval of policy-flagged changes

When the policy engine answers REQUIRE_APPROVAL (for example a write to a protected path), and the
coordinator has an `ApprovalConfig`, the write waits for a human instead of being refused.

- **Flow:** `GuardedWorkspace` asks a `WriteApprover` (`BoardWriteApprover`). It puts a request on the same
  `ApprovalBoard` that section 15 exposes, reading "WRITE 'path' needs approval (rule: reason)". It never
  includes the file content. The reviewer answers through the same endpoint, using the node's id.
- **Result:** APPROVE applies the change to the node's staged copy, like any allowed write. REJECT and
  REQUEST_CHANGES come back to the agent as a DENY carrying the reviewer's comment, so the agent can
  react. If the agent then fails, the node is rolled back as usual and nothing was published.
- **Fails closed:** timeout, stop request, interruption, a request that cannot be registered (the node
  already has one waiting), an approver error, or an approval that cannot be written to the audit log all
  mean DENY. Only an approval that is also in the audit log means ALLOW.
- **Audit:** an `APPROVAL_DECISION` event with `scope=change`, the kind and path, and the decision. The
  actor is the reviewer, or `system` for a timeout or stop.
- **Trade-off, stated plainly:** node-level approval (section 14) holds no thread, but an agent is in the
  middle of a synchronous call and cannot continue without the answer, so this wait holds the worker
  thread running that agent. The wait is bounded by the approval timeout and checks the kill switch every
  50 ms, but many nodes waiting at once can use up the worker pool. A future agent API that can suspend
  would remove this.
- **Path text:** the path comes from an agent, so it is shortened to 200 characters and control
  characters are replaced before a person reads it.

## 17. Reliability metrics

`MetricsCalculator.compute(report, auditEvents)` returns a `RunMetrics` for one finished run. It reads
only the run report and the run's audit events, so the numbers can be recomputed later and cannot drift
from the trail. It keeps no state and starts no threads.

- **Outcome:** nodes by final state, `successRate` (succeeded / all nodes) and `firstAttemptSuccessRate`
  (of the nodes that ran, how many succeeded on the first attempt).
- **Retries and fallbacks:** total attempts, retries (attempts beyond the first) and attempts made by a
  fallback agent. Per node, `NodeMetrics` also has the final state and how long it ran.
- **Rollbacks:** nodes that ended `ROLLED_BACK`.
- **Policy and approvals:** counts of policy decisions by outcome and approval decisions by decision
  (including timeouts and stops), plus total and longest time nodes spent awaiting a human. Waits come from
  the audit timestamps for node-level approval; change-level approvals (section 16) are counted but have no
  wait time recorded.
- **Recovery:** `recoveredNodes` failed at least once and later succeeded; `meanTimeToRecover` is the mean
  time from a node's first failed attempt to its success. `firstFailedNode` is the first node whose final
  outcome was a failure.
- **`auditVerified`** is true only when the report carries a head hash and the events match it, so a
  metrics reader can tell whether the numbers come from an intact trail.
- **Limits:** an empty workflow gives zeros, not NaN. Times use the clock the run used, so a fixed test
  clock gives zero durations. Metrics are per run; there is no store of past runs yet, so no trend over
  time and no HTTP endpoint until a run registry exists.

## 18. Re-planning when an input changes

A person can hand a running workflow a changed input artifact (for example a requirement that changed
halfway through) with `ArtifactUpdateBoard.submit(runId, artifact)`. It returns true only while that run
is active. The coordinator acts on it in its own loop and records what it did as a `REPLAN` audit event.

- **What it does:** every node that already succeeded used the old version, so it goes back to `PENDING`
  and runs again, in dependency order, with its stale result and artifacts removed. A node still `RUNNING`
  cannot be interrupted, so it finishes, and if it succeeded its result is thrown away and it runs again
  (`RESET_AFTER_RUN`). A node waiting for approval is withdrawn from the board and asks again once its
  predecessors have re-run, so a human never approves against inputs that have since changed.
- **Refused, and recorded as `REFUSED` with the reason:** content that did not change, a version that is
  not higher, an artifact that is produced by a node (re-run the node instead), an update while the run is
  stopping, and any update past `ReplanConfig.maxReplans`. The limit stops a flapping input from making a
  run redo its work forever.
- **Nothing is lost:** a run closes its binding only when no update is waiting, so an update the board
  accepted is always either applied or refused in the audit trail.
- **Audit:** `REPLAN` events carry the artifact id, version, old and new content hash, which nodes were
  reset, which running nodes will be discarded and which approvals were asked again.
- **Limits, stated plainly:**
  - Nodes do not declare which artifacts they read, so every node that has run counts as a consumer. A
    change to one input redoes everything that ran, even if some node never looked at it.
  - A re-run node's earlier workspace changes are already published and are not undone; the re-run
    starts from the shared files, so files the first run wrote and the second does not are left behind.
  - Updates are accepted only while the run is active. There is no HTTP endpoint yet, because there is no
    registry of runs to route a request to.

## 19. Agents

All agents implement the same `Agent` interface, so the engine does not know or care which kind it runs.

- **Stub agents (`StubAgents`):** planner, architect, coder, tester, reviewer and deployer. Each derives its
  output only from its input artifacts, so a run is repeatable and a changed requirement visibly changes
  every later artifact (the plan, design and code files carry a short hash of what they came from). They
  do no real engineering and say nothing about how well a model would do. Agents that write files do it
  only through the node's policy-checked workspace, and a refused write fails the node with a message
  naming the path and the rule, never the content. The tester fails by listing what is missing; the
  reviewer approves only a passing test report; the deployer writes a release note to a path that is
  usually protected, so releasing needs a human.
- **`FlakyAgent`:** wraps any agent so its first N calls fail, then it works. It is how the scenarios show
  retries, fallback and rollback on purpose and repeatably.
- **`ModelBackedAgent`:** the seam for a real language model, behind the one-method `ModelClient`. It
  builds a prompt from the input artifacts, marked as data and not instructions, asks the model, and turns
  the answer into one artifact and optionally one workspace file. The model's answer is untrusted text:
  it is never executed, it is cut to a maximum length, a blank answer fails the node, and a file is
  written only through the policy engine, so protected paths, the secret scan and size limits apply to it
  as to any agent. If the model is unavailable the agent uses its fallback agent (and says so in its
  rationale), or fails the node if it has none.
- **Not built yet:** a `ModelClient` that calls a real API. It needs an API key kept outside the code and a
  timeout and size limit on the HTTP call; until then the model agent is exercised with a fake client.
- **Limit worth knowing:** marking artifacts as data lowers but does not remove the chance that text inside
  an artifact steers a real model. The policy engine, the approval step and the audit trail are the real
  safeguards, not the prompt wording.

## 20. Scenarios

Each scenario is a class that builds a workflow, runs it through the real coordinator with stub agents,
and saves three files in `docs/scenarios/`: `<name>-summary.md` (readable), `<name>-audit.json` (the full
hash-chained trail) and `<name>-metrics.json`.

- **Deterministic on purpose (scenario 1):** a `StepClock` moves one second each time it is read, so timestamps and
  durations are the same every run and the saved audit hashes can be compared byte for byte. A chain
  workflow reads the clock in a fixed order. The test suite runs each scenario and compares it with the
  saved files, so a change in behavior shows up as a failing test. After an intended change, refresh the
  files with `.\mvnw.cmd test -Dtest=GreenfieldScenarioTest -Dscenarios.update=true`.
- **No person needed, and honest about it:** `ApprovalAutopilot` answers approval requests from a script.
  Its decisions are recorded under the name `scripted-reviewer`, so a saved trail can never be mistaken
  for a real review.
- **Scenario 1, greenfield (`GreenfieldScenario`):** plan, design, code, test, review, deploy. The coder is
  made to fail once and recovers by retrying inside its node. The deploy node writes to a protected path,
  so that one write waits for approval. Result: all six nodes succeed, 7 attempts for 6 nodes, 1 retry,
  1 recovered node, 3 policy allows and 1 approval-required write that was approved, 33 audit events with a
  verified chain.
- **Scenario 2, brownfield (`BrownfieldScenario`):** the workspace starts with an existing service and test.
  The first coder rewrites the service and drops the existing `resolve` method. Its node runs the existing
  checks against its staged copy, finds the regression and fails, so the damaged file is dropped and never
  published (each attempt stages from the latest shared files). With its one attempt used, the node falls
  back to a careful coder that adds `clicks()` to the file as it is. A documentation node runs in parallel
  with code, test and review on two worker threads, and the deploy node needs both branches. Result: all
  seven nodes succeed, 8 attempts, 1 fallback attempt, 1 recovered node, 1 approved protected write, about
  37 audit events, verified chain. The test checks the facts (the failed attempt's reason, the fallback,
  that `resolve` is still there, that the existing test file is untouched, that deploy starts after review
  and docs) over ten repeated runs, not the bytes: with two threads the event order, and so the hash chain,
  differs between runs. The saved files are one sample run.
- **Scenario 3, ambiguous (`AmbiguousScenario`):** the requirement starts as "Make links expire." While the
  architect is working, a stakeholder (the architect agent, acting for one) submits the clarified text
  ("30 days by default; a link may set its own"). The engine resets the finished plan, discards the design
  that was in progress and redoes both. A second update with identical content is refused ("content
  unchanged") and recorded. The code node needs approval: the scripted reviewer asks for a change, the node
  is asked about again, and after approval the coder receives the comment as the `feedback-code` artifact.
  The tester passes only if the code mentions the clarified expiry, so a build from the vague text would
  fail. Result: all six nodes succeed, 1 applied and 1 refused update, decisions REQUEST_CHANGES 1 and
  APPROVE 2 (the code step, then the protected release write), 48 audit events, verified chain. Like
  scenario 2 it is checked by facts over repeated runs: whether the re-run of the plan is logged before or
  after the discarded design finishes depends on thread timing.
- **Limits:** the timings are from the stepping clock, not wall time, and the agents are stubs, so the
  scenarios show the orchestration and its safeguards, not the quality of real model output. The
  regression check is a stand-in for running the project's own tests. Scenario 1 is a chain so that its
  saved trail is reproducible byte for byte; scenarios 2 and 3 are checked by facts. A change request
  reaches the node as input when it finally runs; it does not send the run back to redo the design.

## 21. Status

- Done: workflow model, node state machine, `WorkflowRun` (atomic claiming and skipping), agent
  contract, node executor, the coordinator (parallel dispatch, joins, failure containment, circuit
  breaker, kill switch), and the audit log (event, hash chain, in-memory log, JSON export) wired into
  `WorkflowRun` and the coordinator, with the head hash in the run report.
- Done: the workspace and per-node staging with rollback (section 12), and the policy engine used by every
  agent write (section 13), both wired into the executor and coordinator.
- Done: approvals with timeout, change requests and kill-switch handling (section 14).
- Done: the approval REST endpoints with an optional shared token (section 15).
- Done: policy-flagged changes are settled by a human through the same board (section 16).
- Done: reliability metrics computed from the report and audit events (section 17).
- Done: re-planning when an input artifact changes (section 18).
- Done: the stub agents, a failure-injecting wrapper and the model-agent seam (section 19).
- Done: the scenario runner and scenario 1, greenfield (section 20).
- Done: scenario 2, brownfield, with a regression caught before publish, a fallback and a parallel branch
  (section 20).
- Done: scenario 3, ambiguous, with a mid-run re-plan, a refused update and a change request (section 20).
- Done: the README (setup, run, test), the architecture overview and the scenarios write-up.
- Not built, and optional: a real model client (it needs an API key kept outside the code), run-level
  rollback, a run registry with HTTP endpoints to start runs, read metrics and submit changed inputs,
  authentication for approvers, and persistence.
