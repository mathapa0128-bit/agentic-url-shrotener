# Agentic URL Shortener

A prototype of an agentic software-engineering system, plus the URL shortener it is meant to build.

The part that matters is the **orchestration layer** (`com.manoj.urlshortener.orchestration`). It runs a
software-delivery workflow as a graph of agent steps and keeps that run safe, bounded and explainable: dependency
gates, parallel branches, bounded retries, fallback agents, per-step rollback, policy guardrails on every write,
human approval checkpoints, dynamic re-planning, a hash-chained audit trail and reliability metrics.

The agents in this prototype are **deterministic stubs**, not a language model. They exist so the orchestration can
be demonstrated and tested repeatably. A model-backed agent sits behind a one-method interface and is tested with a
fake client; no real model is called. See [Limitations](#limitations-stated-plainly).

## Contents

| Document | What it covers |
|---|---|
| [docs/architecture.md](docs/architecture.md) | Architecture overview: components, how a run flows, design decisions and trade-offs |
| [docs/scenarios.md](docs/scenarios.md) | The three scenarios (greenfield, brownfield, ambiguous): decomposition, orchestration, validation |
| [docs/orchestrator-design.md](docs/orchestrator-design.md) | Detailed design of each part of the engine |
| [docs/ai-log.md](docs/ai-log.md) | How AI was used to build this, in my own words |
| [docs/scenarios/](docs/scenarios) | Saved output of each scenario: summary, full audit trail, metrics |

## Setup

You need **JDK 17 or newer** and nothing else. The Maven wrapper downloads Maven, and the app uses an in-memory H2
database, so there is nothing to install or configure. Commands below are for Windows PowerShell; on macOS or Linux
use `./mvnw` instead of `.\mvnw.cmd`.

```powershell
git clone <this repository>
cd agentic-url-shrotener
.\mvnw.cmd clean verify
```

`clean verify` compiles everything and runs the whole test suite. It should end with `BUILD SUCCESS`.

## Run the scenarios (no server needed)

The quickest way to see the orchestration work. Each scenario runs a real workflow through the real engine and
prints a readable summary: nodes, attempts, retries, approvals, the timeline, and whether the audit trail verifies.

```powershell
.\mvnw.cmd -q compile
java -cp target/classes com.manoj.urlshortener.orchestration.scenarios.ScenarioMain all
```

Use `greenfield`, `brownfield` or `ambiguous` instead of `all` to run one. Add a directory as a second argument to
also write the audit, metrics and summary files there. The exit code is 0 only if every selected scenario succeeded
and its audit chain verified.

## Run the URL shortener

```powershell
.\mvnw.cmd spring-boot:run
```

It listens on `http://localhost:8080`.

```powershell
# create a short link (alias and expiresAt are optional)
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/v1/urls -ContentType 'application/json' `
  -Body '{"url":"https://example.com","alias":"demo"}'

# follow it: expect 302 with a Location header
curl.exe -i http://localhost:8080/demo

# click statistics, then delete
Invoke-RestMethod http://localhost:8080/api/v1/urls/demo/stats
Invoke-RestMethod -Method Delete http://localhost:8080/api/v1/urls/demo
```

Errors come back as problem-detail JSON: 400 for a bad URL, alias or expiry, 404 for an unknown code, 409 for an
alias already taken, 410 for an expired link.

### Approval endpoints

The application also exposes the human-approval API of the orchestrator:

```powershell
Invoke-RestMethod http://localhost:8080/api/v1/approvals
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/v1/approvals/<runId>/<nodeId>/decision `
  -ContentType 'application/json' -Body '{"choice":"APPROVE","decidedBy":"you","comment":"ok"}'
```

Set `orchestration.approvals.token` to require an `X-Approval-Token` header. The list is empty unless a workflow is
waiting, and the running application does not start workflows itself yet (see limitations). The scenarios use a
script that answers approvals and signs as `scripted-reviewer`.

## Testing approach

- **Unit and slice tests** for every part of the engine: state machine, executor, coordinator, audit chain,
  workspace, policy rules, approvals, re-planning, metrics, agents, and the REST layers.
- **Concurrency without sleeps:** tests that involve threads use latches and polling with deadlines, and the risky
  ones are repeated.
- **Scenario tests** run each scenario end to end. Greenfield is a single chain and is compared byte for byte with
  its saved output. Brownfield and ambiguous have parallel or timing-dependent parts, so they assert the facts that
  must always hold (the failed attempt's reason, the fallback, which files exist, ordering, approval decisions)
  over repeated runs. Refresh saved output after an intended change with
  `.\mvnw.cmd test "-Dtest=*ScenarioTest" "-Dscenarios.update=true"`.
- **Audit verification** is part of the results: every scenario recomputes its hash chain against the head hash.

## Repository map

```
src/main/java/com/manoj/urlshortener/
  shortening/       the URL shortener (REST API, JPA, Flyway, click recording)
  orchestration/
    model/          workflow definition, nodes, artifacts, retry policy, node states
    engine/         coordinator, node executor, run state, gates, circuit breaker
    agent/ agents/  agent contract, stub agents, failure injection, model-backed agent seam
    policy/         policy engine and rules, guarded workspace
    workspace/      shared workspace with per-node staging and all-or-nothing publish
    approval/       approval board, change-level approvals
    replan/         changed-input board
    audit/          hash-chained audit log
    metrics/        reliability metrics computed from the report and the audit trail
    scenarios/      the three scenarios and the command-line runner
    api/ config/    approval REST controller and Spring wiring
docs/               design, architecture, scenarios, AI log, saved scenario output
```

## Limitations, stated plainly

- Agents are stubs. The scenarios prove the orchestration and its safeguards, not the quality of real model output.
  The model-backed agent is tested only with a fake client, and no API key is used anywhere.
- The running application does not launch workflows over HTTP: there is no registry of runs, so there are no
  endpoints for starting a run, reading its metrics, or submitting a changed requirement. Those work through code
  and the scenarios.
- Approval decisions record a self-reported name. There is no authentication beyond an optional shared token.
- The audit log and workspace are in memory. Nothing survives a restart, and a run cannot be resumed.
- Timings in the saved scenario output come from a stepping test clock, not wall time.
- Rolling back a whole run (undoing nodes that already succeeded) is not built; rollback is per node.

The full list, with the trade-offs behind each choice, is in [docs/architecture.md](docs/architecture.md).
