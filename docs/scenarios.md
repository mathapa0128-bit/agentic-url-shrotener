# The three scenarios

Each scenario builds a workflow, runs it through the real coordinator with the stub agents, and saves its output in
[`docs/scenarios/`](scenarios): a readable summary (`<name>-summary.md`), the full hash-chained audit trail
(`<name>-audit.json`) and the metrics (`<name>-metrics.json`).

For each one this page shows the **decomposition** (how the work is split), the **orchestration** (what the engine
does while it runs) and the **validation** (how the result is checked).

Two honest notes up front. The agents are deterministic stubs, so these scenarios show the control layer, not model
quality. And approvals are answered by a script, `ApprovalAutopilot`, which signs every decision as
`scripted-reviewer`, so a saved trail can never be mistaken for a real review.

To run them yourself:

```powershell
.\mvnw.cmd -q compile
java -cp target/classes com.manoj.urlshortener.orchestration.scenarios.ScenarioMain all
```

## At a glance

| | Greenfield | Brownfield | Ambiguous |
|---|---|---|---|
| Situation | Build from nothing | Add a feature to existing code | Requirement is vague and changes mid-run |
| Nodes | 6, in a chain | 7, with a parallel branch | 6, in a chain |
| Main behaviour shown | Retry, protected-write approval | Regression caught, rollback, fallback, parallel join | Re-plan, refused update, change request |
| Attempts | 7 | 8 | 6 (the redone plan and design are replaced) |
| Retries / fallbacks | 1 / 0 | 1 / 1 | 0 / 0 |
| Re-plans applied / refused | 0 / 0 | 0 / 0 | 1 / 1 |
| Approval decisions | 1 approve | 1 approve | 1 request-changes, 2 approve |
| Audit events (saved sample) | 33 | 37 | 48 |
| Audit chain verified | yes | yes | yes |
| Saved output reproducible byte for byte | yes | no (two threads) | no (thread timing) |

Counts are from the saved sample run. For brownfield and ambiguous the order of some events can differ between runs,
so the tests check the facts that must always hold instead of the bytes.

---

## Scenario 1: greenfield

**Situation.** There is no code. The requirement is "Build a URL shortener: create short links, redirect to the
original, support expiry and count clicks."

### Decomposition

```
plan -> design -> code -> test -> review -> deploy
```

| Node | Agent | What it does |
|---|---|---|
| plan | planner | Turns the requirement into a four-step plan |
| design | architect | Chooses a controller, service and repository layout from the plan |
| code | coder | Writes the controller, service and test files |
| test | tester | Checks that every required file exists and is not empty |
| review | reviewer | Accepts only a passing test report |
| deploy | deployer | Writes a release note to `deploy/release.txt` |

Each node reads only what the node before it produced (plus the original requirement), so the lineage from
requirement to release is a straight line.

### Orchestration

- **Retry.** The coder is wrapped so its first call fails. The node's retry policy allows three attempts, so the
  executor waits, tries again, and the second attempt succeeds. Nobody steps in. The failed attempt wrote nothing, so
  there is nothing to undo.
- **Gates by dependency.** `test` cannot start until `code` has succeeded, and `deploy` cannot start until `review`
  has. The coordinator claims a node only when all its dependencies are done.
- **Policy and approval.** `deploy/` is a protected path. When the deployer writes its release note, the policy
  engine answers *require approval* instead of allow. The write waits on the approval board, the script approves it,
  and only then is the file published. The decision is recorded as a change-level approval.
- **Publish.** Every node works on a private copy of the workspace. Files appear in the shared workspace only when
  the node succeeds.

### Validation

- All six nodes end `SUCCEEDED` and the run ends `SUCCEEDED`.
- Metrics: 7 attempts for 6 nodes, 1 retry, 1 node that failed and recovered, 3 policy allows and 1
  approval-required write, 1 approval, first-attempt success 83%.
- The audit trail has 33 events and its hash chain verifies against the head hash in the report.
- The test compares a fresh run with the saved files byte for byte. The run is a chain on a single worker with a
  stepping clock, so it is identical every time.

Saved output: [summary](scenarios/greenfield-summary.md), [audit](scenarios/greenfield-audit.json),
[metrics](scenarios/greenfield-metrics.json).

---

## Scenario 2: brownfield

**Situation.** A service and its test already exist. The task is "Add click counting to the existing shortener
without changing how links are created or resolved."

### Decomposition

```
plan -> design -+-> code -> test -> review -+-> deploy
                |                           |
                +-> docs -------------------+
```

| Node | Agent | What it does |
|---|---|---|
| plan, design | planner, architect | As before |
| code | careless coder, then careful coder (fallback) | Adds `clicks()` to the existing service |
| docs | doc writer | Writes `docs/CLICKS.md` from the design, in parallel with code, test and review |
| test, review | tester, reviewer | As before |
| deploy | deployer | Needs both `review` and `docs` |

The workspace starts with `ShortUrlService.java` (with `shorten` and `resolve`) and its test.

### Orchestration

- **A regression, caught before it is published.** The first coder rewrites the whole service and leaves out
  `resolve`. Before returning, its node runs the existing checks against its staged copy, finds that `resolve` is
  gone and fails with "regression: existing method 'String resolve(' is gone". The damaged file lives only in the
  staged copy, which is dropped. The shared workspace never sees it.
- **Why the check is inside the node.** A separate test node would only fail after the bad code had already been
  published, and rolling back would then mean undoing another node's work. Checking in the staged copy means the
  failure is contained in the node that caused it.
- **Fallback.** The node has one attempt, so after the failure the executor runs its fallback agent. The careful
  coder reads the current file and adds `clicks()` before the closing brace, keeping everything that was there.
- **Parallel join.** `docs` runs on a second worker while `code`, `test` and `review` proceed. `deploy` is held until
  both branches have succeeded. Because the two branches touch different paths (`src/` and `docs/`), their
  all-or-nothing publishes cannot conflict.
- **Policy and approval.** As in greenfield, the release write to `deploy/` waits for approval.

### Validation

- Final workspace: `ShortUrlService.java` contains `shorten`, `resolve` and `clicks`; the existing test file is
  untouched; `docs/CLICKS.md` and `deploy/release.txt` exist.
- The `code` node's attempts are exactly two: the careless coder failed with a message naming the regression, and the
  careful coder, marked as the fallback, succeeded.
- Deploy starts only after `review` and `docs` have succeeded, and `test` starts only after `code` has.
- Metrics: 8 attempts, 1 retry, 1 fallback attempt, 1 recovered node, first-attempt success 86%; audit chain verified.
- The test repeats these checks ten times. With two threads the audit event order, and so the hash chain, differs
  from run to run (20 different head hashes in 40 runs), which is why it checks facts and not bytes.

Saved output: [summary](scenarios/brownfield-summary.md), [audit](scenarios/brownfield-audit.json),
[metrics](scenarios/brownfield-metrics.json).

---

## Scenario 3: ambiguous

**Situation.** The requirement is "Make links expire." It does not say after how long, or whether a link can choose
its own expiry.

### Decomposition

```
plan -> design -> code [needs approval] -> test -> review -> deploy
```

A chain again, with two additions: the `code` node requires human approval before it runs, and an outside party can
change the requirement while the run is going.

### Orchestration

- **The requirement changes mid-run.** While the architect is working on a design built from the vague text, a
  stakeholder submits a clarified requirement: "Links expire after 30 days by default; a link may set its own
  expiry." The engine accepts it because the run is active.
- **Re-plan.** The engine resets the finished `plan` node to pending. The `design` node cannot be interrupted, so it
  finishes, and because it ran against the old requirement its result is thrown away (recorded as
  `RESET_AFTER_RUN`). Both nodes then run again, in order, against the new text.
- **A pointless update is refused.** A second update with the same content is refused as "content unchanged" and
  recorded. This is the guard that stops a flapping input from making a run redo its work forever.
- **Approval with a change request.** Before `code` runs, the scripted reviewer asks for a change: "Make the per-link
  expiry optional and store it in UTC." The comment is stored as a feedback artifact and the node is asked about again.
  After approval the coder runs with that comment in its input and writes it into the code.
- **Policy and approval.** The release write to `deploy/` still needs its own approval, so the trail shows two
  approvals and one change request.

### Validation

- The tester passes only if the code mentions the clarified expiry ("30 days"). Code built from the vague text would
  fail this check.
- The final requirement artifact is the clarified one, and the plan was rebuilt from it.
- The re-plan sequence is checked in the audit trail: one `APPLIED` event (resetting `plan`, discarding `design`), one
  `REFUSED` event ("content unchanged"), one `RESET_AFTER_RUN` event, and the applied update comes before the first approval decision.
- The approval decisions for `code` are exactly `REQUEST_CHANGES` then `APPROVE`, both by `scripted-reviewer`.
- Metrics: 1 re-plan applied, 1 refused, approvals 2 approve and 1 request-changes; audit chain verified.
- The test repeats these checks ten times. Whether the re-run of the plan is logged before or after the discarded
  design finishes depends on thread timing, so the hash chain varies and the test checks facts, not bytes.

**A limit worth knowing.** A change request steers the coder but does not send the run back to redo the design.
Approval happens before a node runs, so the comment becomes that node's input.

Saved output: [summary](scenarios/ambiguous-summary.md), [audit](scenarios/ambiguous-audit.json),
[metrics](scenarios/ambiguous-metrics.json).

---

## What the scenarios do not show

- **Real model behaviour.** Agents are stubs; output quality, cost and latency of a real model are not exercised.
- **A real person.** Approvals are scripted. The approval endpoints exist and are tested, but no scenario uses them.
- **Failure of the whole run.** All three succeed. Failure paths (rejection, timeout, circuit breaker, kill switch,
  a node that fails with no fallback) are covered by the engine tests, not by a scenario.
- **Wall-clock timing.** Durations come from a test clock that moves one second per reading.
