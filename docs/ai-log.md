# AI Usage Log

Where AI assistance was used, what I reviewed, and what I changed or rejected.

## Entries

- 2026-12-08: Generated copilot-instructions.md with Copilot. Reviewed it, relaxed the
  "every public class" test rule, and added testing, persistence, and orchestration rules.

- 2026-12-08: Merged new dependencies into the pom; caught and removed a leftover duplicate
  `<dependencies>` block that would have broken the build.

- 2026-12-08: Design decisions for ShortUrl: soft delete (keeps click history and audit trail, and a
  code can't be reused for a different URL); expiresAt nullable, null means never expires; unique
  index on code is the real uniqueness guarantee; custom aliases allowed in the same column (single
  redirect lookup path), validated 3-30 chars [A-Za-z0-9_-] with reserved words rejected.

- 2026-12-08: Generated entity/repo/migration/tests with Copilot. Reviewed: entity had no way to
  soft-delete (Copilot used a JPQL update in the test to work around it), so I added `markDeleted()`
  and `isExpiredAt(Instant)`, rewrote that test, and added a test that `existsByCode` counts
  soft-deleted codes. Deliberately did not add a click-count setter; will use an atomic UPDATE for
  analytics to avoid lost updates.

- 2026-12-08: Reviewed Copilot's `ShortUrlService`. Found a check-then-act race in `create()`
  (`existsByCode` then save): two concurrent requests could both pass the check and one would hit the
  unique index, surfacing as a 500. Fixed with `saveAndFlush` + translating
  `DataIntegrityViolationException` (alias -> `AliasAlreadyTakenException`, generated code ->
  `CodeGenerationException`). For generated codes I chose "client retries" over in-transaction retry:
  collision odds are negligible with 62^7 codes, and a failed flush marks the transaction
  rollback-only.

- 2026-12-08: After the `saveAndFlush` change, 3 tests failed with NPE because they still stubbed
  `save()`. I fixed them in two passes (missed two on the first pass), then searched the test file
  for `".save("` to confirm no leftovers. Updated the `never().save` verifications, which would have
  passed vacuously. Added two tests for the concurrent-insert translation and a `ShortUrlTest`
  covering the expiry boundary (expired exactly at expiresAt). Final: all tests green.

- 2026-12-08: API decisions: 302 (not 301) for redirects so browsers don't cache them, which would
  undercount analytics and make delete/expiry ineffective; all errors as RFC 7807 ProblemDetail with
  no internal messages leaked; 404 missing/deleted, 410 expired, 409 alias taken, 503 code
  generation failed (client retries), 400 validation.

- 2026-12-08: Reviewed Copilot's controller/handler. Boot 4 imports were correct. Found: the
  catch-all Exception handler would turn Spring's own 404/405 into 500s; fixed by delegating
  `ErrorResponse` exceptions to their own status, with two tests. Smoke-tested create -> redirect
  against the running app.

- 2026-12-08: Analytics decisions: click count incremented with an atomic UPDATE (`click_count = click_count + 1`)
  instead of read-modify-write, so concurrent redirects can't lose
  updates. Recording is async via an application event and a bounded executor (queue 1000,
  drop-and-log when full), so redirects stay fast and a recording failure never fails the redirect.
  Trade-off: counting is at-most-once (clicks can be lost on a crash or overflow); a durable
  queue/outbox would be the production answer. Referrer comes from the Referer header, truncated to
  512 chars, treated as untrusted input.

- 2026-12-08: Reviewed Copilot's analytics code. Accepted: atomic UPDATE for click count, event-driven
  async recording with a bounded executor (drop-and-log), V2 migration, Boot 4 imports. Found: one
  `never().save` verification in `ShortUrlServiceTest` that I'd missed earlier and was still vacuous (fixed to
  `saveAndFlush`); `ShortUrlService.resolve` read the clock twice (now once). Existing
  service tests needed the new constructor args after `ShortUrlService` gained the event publisher and
  `ClickEventRepository`. Noted: `ClickRecorder` injects itself via `@Lazy` so `recordClick` runs
  through the transactional proxy (self-invocation would bypass `@Transactional`). Smoke-tested
  against the running app: 3 redirects, then /stats showed totalClicks 3.

- 2026-12-08: Had Copilot write `ShortUrlEndToEndTest` (create -> 3 redirects -> stats via Awaitility
  -> delete -> 404, plus duplicate alias -> 409). Verified: no mocks, no Thread.sleep, Boot 4 import
  package confirmed by Copilot via jar inspection. No changes needed.

- 2026-12-08: Orchestrator design decisions (see docs/orchestrator-design.md). Had Copilot generate the
  pure model (`NodeState`, `RetryPolicy`, `WorkflowNode`, `WorkflowDefinition`, `Artifact`) with tests.
  Accepted: in-degree cycle detection (catches self-loops), deterministic ordering via sorted ids,
  immutable collections. Found: `Artifact` accepted any contentHash, which would undermine change
  detection and the audit trail, so the constructor now verifies the hash against the content;
  `Artifact.of` threw NPE where the constructor threw IAE for null content (made consistent). Added
  tests for self-loop, cycle in a larger graph, determinism, immutability and hash tampering.

- 2026-12-08: Had Copilot generate `NodeStateMachine` and its test from my transition table. Accepted:
  independent expected-pairs set in the test (24 legal pairs, all 100 combinations checked), immutable
  map and inner sets, utility class with private constructor. Found: `isAllowed`, `allowedFrom` and
  `isTerminal` gave a confusing NPE on null input (`EnumMap.get(null)` returns null), so they now fail
  fast with a clear message, with a test.

- 2026-12-08: Had Copilot generate `WorkflowRun`, `Agent`, `AgentInput`, `AgentResult` and tests.
  Accepted: all `WorkflowRun` methods synchronized, rejected transitions leave state unchanged,
  defensive copies in the records. Found: `readyNodes()` then `transition()` is a check-then-act race
  for the engine (second caller gets an exception), so I added an atomic `claimReadyNodes()`; the
  generated "exactly once" concurrency test was vacuous (counted D in a list that can't hold
  duplicates), so I replaced it with a test where exactly one thread must claim the join node,
  repeated 100 times. Added missing tests for `AgentInput` and `AgentResult`.

- 2026-12-08: Had Copilot generate `NodeExecutor` (gates, retry/backoff, fallback, stop checks) with
  its records and a test. Accepted: attempt counts, no sleep after the last attempt, fallback with no
  backoff, interrupt flag restored, only `RuntimeException` caught. Found: an entry gate that throws
  left the node stuck in READY with an exception escaping (now treated as a failed gate and SKIPPED);
  a null agent result produced an accidental failure reason; arguments were not validated up front.
  Design correction: backoff blocks the worker thread, and safe-stop must be cooperative (the executor
  moves its own node) or a forced SAFE_STOPPED would make the executor's later SUCCEEDED an illegal
  transition.

- 2026-12-08: Had Copilot generate `WorkflowCoordinator`, `CoordinatorConfig`, `RunReport`,
  `RunStatus` and tests. Accepted: worker-side bookkeeping so a constrained pool sees a tripped
  breaker, cooperative stop, cascade-skip of descendants. Found: (1) two failing branches sharing a
  descendant could both try to skip it (`state()` then `transition()` is check-then-act); the loser
  threw inside the worker before it signalled completion, so the coordinator would wait forever.
  Fixed with an atomic `WorkflowRun.skipIfPending` and by signalling completion in a `finally`. (2) A pool that rejected
  a task also left the coordinator waiting; the node now becomes SAFE_STOPPED
  and the breaker trips. (3) A node's state becomes SUCCEEDED before its outcome is stored, so a join
  node could be dispatched with a predecessor's artifacts missing; nodes are now claimed only after
  their predecessors' outcomes are recorded. (4) Status said SAFE_STOPPED when the breaker tripped
  with nothing left to stop, and could say SUCCEEDED with unfinished nodes; it is now derived from the
  final node states. (5) While writing a test for an `Error` escaping an agent I found that the first
  fix left the node in RUNNING forever and its descendants PENDING; the worker now marks the node
  FAILED, signals completion, then rethrows. Report maps are ordered so saved runs are deterministic.
  Added repeated concurrency tests with timeouts.

- 2026-12-08: Had Copilot generate the audit log core (`AuditEventType`, `AuditEvent`, `AuditHasher`,
  `AuditSink`, `InMemoryAuditLog`, `AuditJsonExporter`) per the design in
  `docs/orchestrator-design.md` section 11. Before writing the exporter, Copilot inspected the actual
  Jackson 3 jar with `javap` instead of guessing the API: confirmed `tools.jackson.core.JacksonException`
  is unchecked, `JsonNode.propertyNames()` returns a `Collection<String>` (not an `Iterator`), and
  `ObjectMapper.readTree(String)` exists. Found: `VerificationResult`'s static factory `valid()`
  collided with the record's own `boolean valid()` accessor (same name, incompatible return type) and
  failed to compile; renamed the factory to `ok()`. Test design: tamper tests build hand-altered
  `AuditEvent`s via the record constructor on a copied list so the static `verify()` is exercised
  independent of `InMemoryAuditLog`; for the "inserted forged event" case, chose a forgery that is
  internally self-consistent (its own hash matches its own content) so it passes in isolation but
  breaks the link to the *next* real event, confirming `verify` reports the following sequence number,
  not the forged one. Added a test showing a truncated tail still verifies as valid, with a comment
  tying it back to the documented limitation that `headHash` (not `verify`) catches truncation. Added a
  `@RepeatedTest(20)` concurrency test: 8 threads x 50 events behind a start latch into one
  `InMemoryAuditLog`, asserting a gap-free 1..400 sequence and a valid chain. Full suite: 781 tests,
  0 failures after adding the package. Not yet wired into `WorkflowRun`/`WorkflowCoordinator`.

- 2026-12-09: Reviewed the audit core before wiring it in and found three problems. (1) `AuditEvent`
  copied `details` with `Map.copyOf(new TreeMap<>(...))`, which drops the sort order; I confirmed the
  iteration order changes between JVM runs, so the JSON export was not deterministic. Replaced it with a
  sorted, unmodifiable copy that rejects null keys and values. (2) `verify` could not detect events cut
  off from the end of a chain (my own test documented this), so I added `verify(runId, expectedHeadHash)`
  which checks the chain first and then that the last event is the saved head hash. (3)
  `VerificationResult.invalid` accepted a blank reason; it now must explain why. A plain-Java check
  found a fourth: a null detail value failed inside `AuditHasher` with a raw `NullPointerException`, so
  the hasher now rejects it with a clear `IllegalArgumentException`. Added tests for sorted details,
  null rejection, head-hash truncation/extension/empty-log cases, and two pinned hash values that I
  computed with an independent Python implementation to check the encoding. Design note section 11 and
  section 10 updated to match. Next: wire the audit log into `WorkflowRun` and the coordinator.

- 2026-12-09: Wired the audit log into the engine. Copilot was not available for this slice, so I had
  Claude design and implement it directly, and I checked it by building and running the tests myself.
  `WorkflowRun.transition` now calls a `TransitionListener` under the run's lock, after the state
  change, so audit order equals state order; claim and skip already go through `transition`, so one
  hook covers every path. The coordinator records run started, node outcome and run finished, and the
  listener records each node transition. Decision I want to be able to explain: a sink failure must
  not escape into the lock or a worker, because `claimReadyNodes` would leave already-claimed nodes
  stuck in `READY`. So the coordinator swallows it, trips the circuit breaker (nothing runs without an
  audit trail) and leaves the head hash null to mark the trail incomplete. `RunReport` now carries the
  run id and head hash so `verify(runId, expectedHeadHash)` can catch a truncated trail. Kept the old
  `CoordinatorConfig` and `RunReport` constructors so the existing tests did not change. Added
  `AuditSink.headHash`. New tests: listener behavior in `WorkflowRunTest` (incl. a concurrent claim
  repeated 50 times) and `WorkflowCoordinatorAuditTest` (valid chain, failure reasons, truncation
  detected through the saved head hash, no sink, bad run id, sink broken from the start and midway,
  50 parallel runs).

- 2026-12-09: Built the workspace (`Workspace`, `WorkspaceSnapshot`) that agents will write into and
  that rollback restores. Claude designed and implemented it directly (no Copilot available). Design
  choices I want to be able to explain: whole-copy snapshots rather than diffs, because files are small
  text and a full copy makes rollback obviously correct; path validation (no `..`, no absolute paths, no
  backslashes) as the first guardrail so a write can never escape the workspace; size and file-count
  limits against a runaway agent; a length-prefixed content hash so it can later trigger a re-plan.
  The check I ran found a real bug: a blank snapshot label threw, but only after the id counter had
  already moved on, so ids would have skipped a number. Fixed by advancing the counter only after the
  snapshot is built, with a test. Not connected to the executor yet.

- 2026-12-09: Built the policy engine (`PolicyEngine`, five rules, `GuardedWorkspace`). Claude designed
  and implemented it directly. Decisions I want to be able to explain: deny beats require-approval so a
  human is never asked to approve a change that also leaks a secret; the engine fails closed when a rule
  throws and when the decision cannot be audited; decisions never contain the matched secret, only its
  kind, so the audit export stays safe (there is a test for it); path matching ignores case because the
  workspace may later be written to Windows; the dependency rule denies a pom it cannot parse rather than
  guessing. Honest limit: the secret scan is a pattern list and will miss credentials that do not look
  like the ones it knows. I also added `Workspace.isValidPath` so the safe-path rule and the workspace
  use one definition. Not yet used by the executor, and approvals still need an API.

- 2026-12-09: Connected the workspace and policy engine to the executor. Claude designed and implemented it
  directly. The important decision: my plan was "snapshot before a node runs, restore on failure", but with
  parallel branches sharing one workspace that would also wipe out a sibling's good work. So I switched to
  per-node staging: each attempt starts from the latest shared files, the agent writes to its own copy,
  success publishes only the difference, and failure drops the copy (the state becomes `ROLLED_BACK`).
  Publishing is all-or-nothing and detects two parallel nodes changing the same file; the loser's attempt
  fails with a workspace conflict and is retried from the new state. The check that matters here: a
  100-round race where two nodes write the same file, always exactly one ROLLED_BACK. Kept old constructors
  so earlier tests did not change. Not done yet: run-level rollback and an audit event for the publish.

- 2026-12-09: Added human approvals to the engine. Claude designed and implemented it directly. The main
  decision: a waiting node must not hold a worker thread, so the request goes on an `ApprovalBoard` and the
  decision, the timeout and the kill switch all come back to the coordinator loop as events. The test that
  shows it: with one worker thread, a sibling node still runs while another waits for approval. The
  decision-versus-timeout race is settled by whichever removes the request from the board first. I chose
  that rejections and timeouts do not count toward the circuit breaker, because they are human outcomes,
  not agent failures. While testing, the first version recorded rejections without the reviewer's comment;
  the test caught it and it is fixed. Honest limits: `decidedBy` is self-reported (no login yet), and there
  is no REST endpoint, so only code can decide for now.

- 2026-12-09: Added the REST API for approvals (list pending, post a decision). Claude designed and
  implemented it directly, copying the style of my existing `ShortUrlController` and its tests. I chose to
  keep validation in `ApprovalResponse` so the API and the engine cannot disagree, and to add an optional
  shared token header. Honest limits: the token is one shared secret, not a login, so `decidedBy` is still
  self-reported, and with no token set the endpoints are open. Claude could not compile Spring code in its
  sandbox, so these tests were only checked by running them on my machine.

- 2026-12-09: Made approvals cover policy-flagged writes, so a write to a protected path waits for a human
  instead of just being refused. Claude designed and implemented it directly. The honest design problem: an
  agent calls the workspace in the middle of its work and cannot continue without an answer, so unlike
  node-level approval this has to hold the worker thread. I accepted that and kept it safe: the wait is
  bounded by the approval timeout, it watches the kill switch, and everything that is not a clear,
  audited approval means deny. The reviewer's comment goes back to the agent on a reject. While testing, a
  helper I wrote for a broken audit log did not compile because the audit interface has two methods, so
  that test became an anonymous class. Not done: many waiting nodes can use up the worker pool.

- 2026-12-09: Added run metrics: success rate, first-attempt success rate, retries, fallback use, rollbacks,
  policy and approval counts, approval wait time, mean time to recover and run duration. Claude designed and
  implemented it directly. The decision I agree with: the numbers are computed only from the run report and
  the audit events, never from live counters, so anyone can recompute them from the saved trail, and a
  `auditVerified` flag says whether that trail still matches its head hash. Tests use a clock I move by hand
  so the durations are exact (for example approval wait 10 s, recovery 10 s, run 60 s), plus one real run
  with a flaky agent. Not done: no HTTP endpoint yet, because there is no store of past runs to read from.

- 2026-12-09: Added dynamic re-planning: when an input artifact changes while a run is going, the work that
  used the old version is redone. Claude designed and implemented it directly. The hard part was a node that
  is running when the change arrives: it cannot be stopped, so it finishes and its result is thrown away.
  Waiting approvals are withdrawn and asked again, because a person should not approve against inputs that
  have changed. I kept three guards: a version must go up, an artifact owned by a node is refused, and a
  per-run limit stops a flapping input. Every outcome, including refusals, is an audit event. Honest limits:
  nodes do not declare what they read, so every node that ran is redone, and a redone node's earlier
  workspace files are not cleaned up. The update API is code only for now.

- 2026-12-09: Added the agents. Claude designed and implemented them directly. I chose deterministic stub
  agents (planner, architect, coder, tester, reviewer, deployer) so every run and test is repeatable, a
  wrapper that makes an agent fail its first few calls so retries and rollback can be shown on purpose, and a
  model-backed agent behind a one-method interface. I did not give Claude an API key, so the real model call
  is a later, optional step; for now the model agent is tested with a fake client. The decisions I agree
  with: model output is treated as untrusted text, only reaches files through the policy engine, and the
  agent falls back to a stub when the model is unavailable. One thing the full-pipeline test taught me: when
  a human rejects a protected write and the node has a retry left, the agent asks again, so a reviewer sees
  the request twice. Honest limit: stubs prove the orchestration, not the quality of real model output.

- 2026-12-09: Built the scenario runner and the first scenario, greenfield. Claude designed and implemented
  it directly. The decision I care about: the run must be reproducible so the saved audit trail can be
  checked. So the clock steps one second per read, the workflow is a chain, and a test runs the scenario
  and compares the result with the saved files byte for byte (Claude also ran it 30 times and got the same
  output every time). Approvals are answered by a script that signs as `scripted-reviewer`, so the trail is
  never mistaken for a real review. I did not keep a parallel branch in this scenario, because event order
  across threads is not fixed and would break the byte comparison; parallel work is tested elsewhere.
  Claude also wrote its own small JSON writer for the saved files. Claude's first draft of the scenario text
  claimed the coder's first attempt had its files discarded, but that attempt failed before writing
  anything; Claude caught it when reading the generated summary and fixed the sentence.

- 2026-12-09: Built the second scenario, brownfield. Claude designed and implemented it directly. The workspace
  starts with an existing service and test, and the task is to add click counting without breaking what is
  there. The first coder rewrites the file and drops `resolve`; its node runs the existing checks on its
  staged copy, fails, and the staged file is thrown away, so the bad version never reaches the shared
  workspace. A careful fallback coder then edits the file in place. A docs node runs in parallel and the
  release waits for both branches. Decision I agree with: the regression check lives inside the node, because
  a separate failing test node would only fail after the bad code was already published. Claude found that
  two worker threads give a different hash chain on nearly every run (20 different head hashes in 40 runs),
  so this scenario's test checks facts and ordering over repeated runs instead of comparing bytes. Honest
  limit: the regression check is a stand-in for running real tests.

- 2026-12-09: Built the third scenario, ambiguous. Claude designed and implemented it directly. The requirement
  starts vague ("make links expire") and is clarified while the architect is still running. The engine resets
  the plan, throws away the design in progress and redoes both, and a second update that changes nothing is
  refused and logged. Before coding, the scripted reviewer asks for a change; the coder gets that comment as
  input after approval. The tester only passes if the code reflects the clarified text. To make the clarification
  arrive at a known moment, Claude had the architect submit it and wait until the engine logged its answer. A
  limit I want to be honest about: a change request does not send the run back to redo the design, it only
  steers the coder, because approval happens before a node runs. The hash chain differs between runs (5
  different head hashes in 40 runs, from thread timing), so this test checks facts over repeated runs.

- 2026-12-09: Wrote the final documents: the README, an architecture overview and a page for the three scenarios,
  and brought the design doc in line with what was built. Claude drafted them directly from the code and the saved
  scenario output. I also had Claude add a small command-line runner so a reviewer can run all three scenarios
  without starting the server. What was caught along the way: the first README example for the approval endpoint
  used the wrong JSON field (`decision`, when the code reads `choice`), which Claude found by reading the request
  class; the scenario 3 timeline printed a line ending in "for" with nothing after it, which was fixed in the report
  writer; the design doc still described Micrometer metrics, a real model agent for requirements and run-level
  rollback as planned, none of which exist, so those sections were rewritten; and a sentence in the scenarios page
  claimed more than the test actually checks, so it was narrowed to match. I kept a limitations section in the
  README and the architecture doc on purpose: stub agents, in-memory state, no run registry or authentication, and
  rollback only per node.

- 2026-12-09: Overall. The URL shortener was built earlier with Copilot. The orchestration layer was designed and
  written with Claude directly, one slice at a time, with each slice's tests mirrored by plain-Java checks that
  ran before I ran the real build. No real model is called anywhere: the agents are deterministic stubs, and the
  model-backed agent is tested only with a fake client. So the scenarios show the control layer (gates, retries,
  rollback, policy, approvals, re-planning, audit, metrics), not what a real model would produce.
