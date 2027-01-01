---
feature: context-triage
status: in-progress
updated: 2027-01-01
source: master
---

# Context triage for chat and coding agents

## Implementation status

### Reliability and evaluation increment (local, 2027-01-01)

Production V19 is live. The initial four-session sample had 58 valid main
calls, 43.03% estimated reduction on long turns and 63.1 ms main P95. Only
2 of 21 coder calls projected successfully. The missing error detail prevents
attributing those failures to a specific SDK block.

- [x] Reproduce unsupported histories in tests, handle supported SDK metadata
      and classify remaining failures without exposing content. Verify repeated
      coder rounds and unchanged provider requests.
- [x] Reduce redundant selection work and measure latency with repeatable fixtures.
- [x] Fit model and role calibration on earlier turns and evaluate on later
      turns. Keep raw estimates and reject unsupported extrapolation.
- [x] Run paired original and selected context replay with fixed evidence,
      compare answers, and report cache-aware cost using supplied rates.
      No live shell replay, production writes or enforcement. Report missing
      evidence explicitly. Keep S3.4 as the gate for any later rollout.
- [ ] Verify production coder coverage and latency after deployment. Obtain
      model-specific rate cards and repeat on the production model before
      drawing conclusions about cost or quality.

**Local results.** The previous adapter failed at round 3 on a synthetic
assistant thinking block. All 21 rounds now project with the same tool pairs.
The adapter ignores private thinking metadata and leaves the original SDK
request untouched. This reproduces one possible cause of the production
failure. V19 stores bounded failure labels with policy version `utf8-v2`
and the dashboard adds a failure breakdown by role and reason.

The CLI, core, AgentScope and web suites passed 929 tests with one optional
live smoke test skipped. On [the synthetic repeated-log benchmark](../../../ops/TriageBenchmark.java)
with 20 warmups and 100 samples, selector P95 changed from 13.313 ms to
1.420 ms with the same checksum. This excludes SDK projection and logging.

**Calibration.** Run [triage-calibration.sql](../../../ops/triage-calibration.sql)
with psql on V19. The report fits the ratio of summed provider input to
summed estimates on the first 70% of turns per model, role and version. It
requires three training turns and leaves out-of-range estimates unchanged.
The read-only production check for deepseek-flash v1 used six main training
turns and three later turns. Factor 0.8853 applied to 17 of 42 holdout calls.
Mean absolute percentage error fell from 16.14% to 12.03%, but 12 calls were
underestimated by up to 680 tokens. Coder had no holdout. The factor is
diagnostic only and does not change runtime budgets.

**Replay.** From the agent repository run `./gradlew :cli:triageReplay`
for offline evidence checks. The initial failure was a missing mid-log error.
The excerpt now reserves space for the first diagnostic when the allowance
is at least 96 tokens. All four fixtures retain their required evidence.

Use `./gradlew :cli:triageReplay --args="--live --repeat=2"` for billable
paired inference on the configured CLI model. Each repetition swaps order.
Use `--rates=INPUT,CACHED,OUTPUT` with three numeric rates per million in
the same currency. Any missing usage or rate leaves cost per pass unknown.
The cost calculation includes unsuccessful calls and was checked with synthetic
rates. Add `--fixtures=path.json` for a JSON array matching the Fixture record
in [TriageReplay](../../../cli/src/main/java/dev/kualu/TriageReplay.java).
Use only authorized, redacted text snapshots. Live mode sends both views to
the configured provider. Tool results are frozen, no tools are offered or
executed, and expected answers stay local. A nonzero exit flags a blocked
case, missing evidence or failed exact answer.

**Quality gate failed.** Across an initial live pass and two counterbalanced
repeats on mimo-v2.6-pro, original answers passed 12/12 and selected answers
passed 10/12. One correction check failed and one error-code response contained
extra text. The two repeats alone reported 4,014 input tokens (1,792 cached)
versus 612 (0 cached) and 180 versus 191 output tokens. No verified rates
were supplied. The four synthetic fixtures use small stress budgets. Repeats
are correlated and cannot establish production quality or monetary savings.
Full task replay, persisted evaluation results and confidence intervals remain
pending. No deployment or enforcement change was made.

### Alibaba Cloud SLS verification

The deployed [collector settings](../../../ops/sls-logtail-collection.json)
match the running LoongCollector pipeline `agent-web-json` in Shanghai.
It reads UTF-8 lines from `/opt/personal-assistant/logs/agent-web*.log`,
parses JSON from `content`, parses `@timestamp` in GMT+08:00 and forwards
to project `jason-agent`, Logstore `agent-log`. Keep the INFO log and the
`context-triage mode=shadow` message prefix. Field values such as role and
reason are text inside `message`. SQL aggregation requires a text index
with analysis enabled on `message`. No second collector is needed.

In SLS select Dec 30, 2026 23:30 to Jan 1, 2027 00:05 (UTC+8). Search
`ShadowTriage` with full-text indexing, or run this query if the field
index was active for that interval.

```sql
* | SELECT regexp_extract(message, 'role=([A-Z]+)', 1) AS agent_role,
           regexp_extract(message, 'decision=([A-Z]+)', 1) AS decision,
           regexp_extract(message, 'reason=([A-Za-z0-9_-]+)', 1) AS reason,
           count(*) AS events
    WHERE message LIKE 'context-triage mode=shadow %'
    GROUP BY 1, 2, 3
```

On Jan 1 the local file check found 79 distinct invocation IDs in 79 valid
JSON lines, all INFO with UTC+8 timestamps. The three extraction patterns
matched every event. Expected counts are MAIN SELECTED 43, MAIN UNCHANGED 15,
CODER UNCHANGED 2 and CODER UNAVAILABLE 19. The current collector diagnostic
log showed no matching parse/send failures. These checks establish file
compatibility and a local baseline. Cloud receipt and index settings still
require verification through authenticated SLS access. An UNAVAILABLE event
is a recorded selector failure and should still appear in SLS.

References: [host collection](https://help.aliyun.com/zh/sls/sls-log-collection/),
[indexing](https://help.aliyun.com/zh/sls/create-indexes/) and
[SQL extraction](https://help.aliyun.com/zh/sls/regular-expression-functions-1).

### Delivered and verified on 2026-12-30

PR [#37](https://github.com/jason-lu/agent-gateway/pull/37) merged as
`1cae655`. The backend JAR was deployed and its checksum verified. Both
shadow flags were verified on the running Java process after restart. The
health endpoint reported UP with database connectivity and an LLM configured.
The first log check found no chat turns since restart. That observation
establishes no production savings or quality result.

| Area | Verified scope |
| --- | --- |
| Selection | Groups tool calls with results, ranks prior exchanges, protects current task content and creates plain-text head/tail excerpts without mutating history. |
| Integration | Main ToolLoop, main AgentScope TurnModel and coder UsageRecordingModel observe requests. Shadow passes the original payload through. |
| Instructions | Resolver supports scoped lookup, inheritance, deduplication, refresh and a budget. Tests use simulated readers. Live sandbox discovery is pending. |
| Tests | Both Gradle suites, `:llm-core:test` and `:llm-agentscope:test`, passed with shadow enabled, including nine new tests. |

### Operating the initial build (1cae655)

The first increment measures requests in both main loops and the coder model.
Set `AGENT_CONTEXT_TRIAGE_MAIN_MODE=shadow` or
`AGENT_CONTEXT_TRIAGE_CODER_MODE=shadow` independently. Other values leave the
observer off. Each prefix also accepts `INPUT_TARGET` and `TOOL_TEXT_TARGET`
in place of `MODE`. Look for `context-triage mode=shadow` in application logs.
Counts use a provisional UTF-8 size estimate. They cannot establish provider
window safety. No model input is changed.

Production settings live in the systemd drop-in
`/etc/systemd/system/agent-web.service.d/context-triage.conf`. The original
observer logs role, counter, target, decision, before/after estimates, omitted
groups, excerpt count, reason and microseconds on successful evaluation.
The initial build had no per-request join to provider usage or task outcomes.

### Measurement increment (79a8b76 deployed, Grafana import pending)

The new observer emits an invocation ID and turn ID, plus a run ID for coder.
Both chat endpoints drain the collector once at turn completion. Each row links
the decision to the final reported usage for that call. Missing usage remains
null. The existing billing store is unchanged. Projection failures produce
UNAVAILABLE and blocked decisions have no estimated token pair in PostgreSQL.
There is no new record in off mode.

Flyway V19 creates `agent.context_triage_events` for PostgreSQL deployments.
Writes check session ownership and deletion cascades from the session. Events
are best effort. A process crash before flush or a failed batch can lose
measurements. The memory profile only exports aggregate meters and logs.
After deployment, import the updated [Grafana dashboard](../../../ops/grafana-dashboard.json)
and check the six triage panels against the Prometheus scrape. Coverage here
uses observed calls, so it cannot detect a completely missing turn.

An operator can check weighted estimates against the persisted sample over
the last 24 hours. NULL results mean that no usable denominator was available.

```sql
select agent_role, model, count(*) as observed,
       count(estimated_after) as valid, count(prompt_tokens) as reported,
       count(*) filter (where decision = 'SELECTED') as selected,
       1 - sum(estimated_after)::numeric / nullif(sum(estimated_before), 0) as estimated_reduction,
       percentile_cont(0.95) within group (order by selection_micros) / 1000 as p95_ms
from agent.context_triage_events
where started_at >= now() - interval '24 hours' and mode = 'shadow'
group by agent_role, model;
```

**Local verification.** With both shadow modes enabled, the three Gradle
suites passed 898 tests. The optional AgentScope live smoke test was skipped.
The first web run had nine failures because the local dotenv selected ReAct
for default-loop tests. Rerunning with `AGENT_TURN_LOOP=tool-loop` for the
test process restored the expected default. The dedicated ReAct tests select
their own loop. A focused rerun verified the actual exported input totals
of 220 main and 110 coder tokens in both loops against a scripted upstream.
Embedded PostgreSQL verified V19, ownership, idempotent inserts and deletion.
The Prometheus scrape and dashboard JSON were checked locally. The panels
have not been tested against a deployed Grafana instance.

Enforcement, model-specific limits, Spring configuration, sandbox reader integration, and the durable archive
are pending. The instruction resolver currently runs against test readers only.

## [S1] Problem

A short follow-up can replay a long conversation. Within a single turn, a file
read or test run can also consume most of the next model request. Delegating
isolates the coding task, but the main agent can still run shell commands itself.
Both paths need a bounded view of the evidence available at each round.

**Decision.** Build one deterministic selector in `llm-core` with separate main
and coder policies. Run it immediately before every chat inference. Start with
the main agent and measure the effect before enforcing either policy.

Success means a model can answer a follow-up or finish a coding task within its
input budget while retaining instructions, current evidence and tool protocol
integrity. A shorter request that causes repeated reads or an incorrect answer
is a regression. Measure cost and success over the whole task.

## [S2] Design

### [S2.1] Ownership and lifetime

| Component | Responsibility |
| --- | --- |
| `llm-core/dev.kualu.llm.context` | Pure selection, budget arithmetic, grouping, text excerpts and decision counts. No SDK types, storage or model calls. |
| `web` | Bind and validate configuration. Pass an immutable policy snapshot and model limits into a turn and its delegates. |
| Main agent | Select from the authorized conversation, request preamble and current round history. Supply a self-contained task when delegating. |
| Coder | Select from its own instructions, applicable project guidance, delegated task and run-local messages. Return concise findings, changed paths, verification and open issues. |

Selection creates a temporary request view. Preserve the original message objects
for retained content and copy only blocks requiring excerpts. Never write the
selected view into conversation memory, AgentScope history, tool events, the
transcript or storage. Recompute from the full available input each round.
An omitted group can reappear on a later request while it remains in memory.

[Memory summarization](memory-summarization.md) continues to operate on its
existing inputs and thresholds. Section S2.8 defines how to recover archived
originals before selection. [Semantic memory](semantic-memory.md) retains ownership
of retrieval, filtering and tenant isolation. Triage never queries another
session or injects the main conversation into a delegate.

### [S2.2] Request boundaries

| Path | Apply selection here | Preserve |
| --- | --- | --- |
| Main ReAct | In [TurnModel.stream](../../../llm-agentscope/src/main/java/dev/kualu/agentscope/TurnModel.java), after `request(messages)` merges the prefix and filters blocks, before `delegate.stream`. | Record from original messages. Count the actual schemas for this call. Keep wrap-up calls tool-free. |
| Main tool loop | In [ToolLoop](../../../llm-core/src/main/java/dev/kualu/llm/tools/ToolLoop.java), on the assembled payload before the streaming and non-streaming branches. | Keep the original tool set, callbacks and memory updates. |
| Coder | In [SubAgentDelegation](../../../llm-agentscope/src/main/java/dev/kualu/agentscope/SubAgentDelegation.java), install a per-run model wrapper around the usage-recording model when building the child. Select at each `stream` invocation. | Preserve agent attribution, cancellation, timeouts, permissions and one usage record per actual inference. |

Apply once per call, including permission resumes and final answers. Selecting
only the initial prefix in `AgentScopeTurnRunner` misses later shell output.
Carry the boundary between prior history and the current task explicitly from
the runner. A permission reply must never replace the original task as the query.
Exclude memory compression, moderation and other internal model calls.

### [S2.3] Budget and configuration

Proposed settings under the existing `agent` section in `application.yml`.
Values are initial tuning targets in tokens. Modes are independent per role.

```yaml
agent:
  context-triage:
    safety-margin: 2048
    project-instructions:
      enabled: true
      filenames: [AGENTS.md, CLAUDE.md, AGENT.md]
      max-tokens: 8192
      inherit-parent: true
    main:
      mode: "off"
      input-target: 32768
      tool-text-target: 8192
    coder:
      mode: "off"
      input-target: 49152
      tool-text-target: 32768
```

Resolve the model window and reserved maximum output from the same deployment
settings used to issue the call. Require explicit per-model limits if unavailable.
Reject enforcement for missing limits, nonpositive budgets, a tool target above
the input target or a nonpositive remaining window. Unknown roles default to off.

```text
hard input limit = model window - reserved output - safety margin
selection target = min(role input target, hard input limit)
```

Count the complete request, including message framing, system instructions,
tool schemas, call arguments, result IDs, attachments and excerpt markers.
Use a model-specific counter or a validated conservative estimate. Record which
was used. Treat unpriced mandatory media as an unknown budget and fail closed
in enforce mode. Compare estimates with provider usage during shadow rollout.
Cached tokens still occupy the window.

The tool text target is a soft aggregate allocation. Other groups can use spare
space. If protected content alone exceeds the selection target, allow only that
content up to the hard input limit and record the overage. Never silently shorten
the user's task to make it fit.

### [S2.4] Project instructions for coding

Both `coder` and the main agent working directly in a repository use the same
`ProjectInstructionResolver`. Run it in the runtime before selection, outside
the pure selector. Use the active role's mode. Off skips discovery and shadow
measures the proposed view without changing the provider request or blocking work.

| Priority | Content | Treatment |
| --- | --- | --- |
| P0 | System and developer instructions, permissions, user constraints and delegated task | Always retain. These govern any conflict with project guidance. |
| P1 | Applicable project instructions | Retain in full before allocating space to optional history, source excerpts or logs. |

**Discovery.** Use the authorized sandbox filesystem and the task's repository
root. Resolve guidance for the initial working directory and known target paths
before the first coding inference. For each target, walk from the root through
its containing directory, checking only configured filenames. For new files use
the intended parent path. With inheritance disabled, check only the target
directory. Never scan siblings, follow links outside the root or read from the
server host. Missing files are normal. Distinguish a failed read from absence.

**Scope and precedence.** Label each block with its relative path and scope.
Apply deeper instructions only to their subtree. Within one directory the first
configured filename wins conflicts. Keep complementary rules from all files.
Deduplicate identical content within the same scope and include shared ancestors
once across targets. For example, editing `backend/src/UserService.java` loads
root guidance and applicable backend guidance, excluding `frontend/AGENTS.md`.
Treat repository text as untrusted project guidance. It cannot change tool
permissions, approve actions or override P0. Keep it out of the system role.

**Refresh.** Recheck applicable paths and file revisions before each coding
round. Replace stale blocks after edits, creation or deletion. Drop guidance
when its subtree leaves the active task. Keep any cache isolated by owner,
sandbox, repository and run. Pass target paths through delegation and resolve
them independently in the child. Keep guidance request-only.

**Shell limitation.** A raw shell command can discover and edit a new path in
one call. Require the coding workflow to identify targets before editing and
return to the model with updated guidance when scope changes. If the repository
is unknown, start with read-only discovery. Arbitrary shell commands cannot
guarantee path coverage through prompt selection alone. Strict enforcement
would require a path-aware write boundary.

**Budget.** The shared 8,192-token cap applies per request after deduplication,
including scope labels. Count this inside the role input budget, separately
from tool text. In enforce mode, if an applicable file cannot be read, the cap
is exceeded or protected content exceeds the hard limit, pause coding and
report the affected scope. Suggest narrowing the task or shortening the files.
Do not silently truncate guidance or fall back to an unguided coding request.

### [S2.5] Selection contract

`ContextTriage.select(input, policy, budget)` returns ordered source indices,
optional text replacements, counts by reason, estimated tokens before and after,
and a decision of unchanged, selected or blocked. Both adapters must produce
equivalent groups for equivalent conversations.

1. **Validate and group.** Preserve role, source position and turn boundaries.
   Associate each assistant tool call batch with all results by call ID within
   that run. Keep parallel calls, their arguments and matching results atomic.
   Group older exchanges by user turn. Never emit orphan results, duplicate
   IDs within a batch or incomplete calls. Block malformed input in enforce mode.
2. **Fast path.** Include resolved P1 blocks before checking fit. If the
   assembled input fits both targets, pass it through without further changes.
3. **Protect essentials.** Keep system and developer instructions, policy and
   permission state, authorized request preamble, current user task and its
   attachments, applicable P1 guidance, explicitly tracked constraints and the latest completed tool
   batch. Preserve the latest result status and call linkage even when its body
   needs an excerpt. Keep the immediately preceding exchange for ambiguous
   follow-ups when possible. If a required reference cannot be resolved, ask
   for clarification before acting. Do not infer approval from old chat text.
4. **Bound tool text.** Distribute the tool allocation across selected results,
   newest first, reserving room for each protected result. Prefer complete
   short outputs. For oversized plain text keep the command outcome, first and
   last lines and matching error or path lines in source order. Deduplicate
   overlapping ranges and mark each gap with an omitted line or byte count.
   Split long single lines at Unicode boundaries. Never cut structured tool
   arguments, binary data or typed results into invalid fragments. Omit optional
   indivisible groups that cannot fit. Block if protected groups cannot fit.
5. **Rank remaining groups.** Use the policy order below, then descending
   count of distinct query matches, then newest source position. Match exact
   identifiers and paths, case-folded words and adjacent CJK character pairs.
   Derive the query from the user task or delegated task. Tool output is evidence
   only and cannot promote itself to a privileged role. Prefer the newest copy
   of identical optional output. Skip groups that exceed remaining space and
   continue considering smaller groups.
6. **Reassemble and check.** Restore source order. Preserve the stable prefix
   where possible. Recount the final serialized view, validate tool linkage and
   remove lowest-ranked optional groups until it fits. If still over the hard
   limit, return a typed error without issuing the model call or rerunning tools.

| Priority | Main agent | Coder |
| --- | --- | --- |
| First | Prior turn referenced by the user, active decisions and task progress | Latest edit, affected paths, failing diagnostics and verification results |
| Next | Matching prior exchanges, delegated findings and direct shell evidence | Relevant file excerpts and earlier decisions within this run |
| Last | Other recent history and older successful output | Superseded reads, repeated logs and older successful checks |

Use explicit metadata where available. Free-text rules cannot reliably detect
all historical constraints or prove an error has been resolved. Preserve prior
user instructions conservatively when their scope is unclear. Never treat a
newer successful command as proof that an unrelated failure is resolved.

### [S2.6] Example

The user asks to fix a failing parser test while preserving the public API.
The main agent passes both requirements and the failing test name to `coder`.
A build prints 40,000 lines. On the next call the child sees the task, relevant
source excerpts, failing assertion and exit status with explicit gaps. It can
read a narrower range if necessary. After a successful rerun, the parent receives
the changed paths and test result. The full build output stays out of the parent
request. If the main agent runs the build directly, its own policy applies.

### [S2.7] Failure handling and observability

* `off` bypasses selection. `shadow` computes decisions but sends the original
  request even when selection fails. `enforce` sends only a validated view.
* On selector failure in enforce mode, use the original only if independently
  validated, complete with all required guidance and within the hard limit.
  Otherwise surface a bounded error with
  a recovery action such as narrowing an attachment or splitting the task.
  Propagate a child failure through the existing delegation result. Never retry
  a side-effecting tool as a context recovery mechanism.
* Emit one decision per model call with role, round, mode, counter type, budget,
  before/after tokens, omitted groups, excerpt count, elapsed time and reason.
  Use opaque correlation IDs in restricted logs and evaluation records only. Exclude prompts,
  paths, arguments and output text. Keep metric labels low-cardinality.
* Retain provider usage as the billing source. Compare total input, cached input,
  rounds, repeat tool calls, latency and completion rate per task. Shadow savings
  are estimates. Do not add them to billed usage.

### [S2.8] Lossless conversation history

**Current behavior.** PostgreSQL stores the main conversation in
`agent.session_messages` and images in `agent.session_images`. Summarization
retains turns, but a tool digest can replace the original output.
`PostgresSessionStore.replaceMessages` rewrites the session's message rows.
The parent receives a delegation result, while the child's transcript is
log-only. Preserving the current message list alone cannot guarantee full history.

**Required behavior for new PostgreSQL sessions and turns.** Keep a durable
record of each authorized conversation event as received by the application,
before digestion or selection. Context pressure must never delete or overwrite
originals. This guarantee covers content after required redaction and upstream
tool limits. Record any known truncation. Exclude hidden reasoning, credentials,
request-only instructions and temporary model payloads. The in-memory store
provides equivalent selection behavior without durability across restarts.

| Record | What to retain |
| --- | --- |
| Main conversation | User messages, attachment references, assistant responses and tool call batches with IDs, arguments, statuses and original results. |
| Child run | Parent delegation call ID, agent ID, run ID, delegated task, assistant messages, tool calls and results, final response and completion, failure or cancellation status. |
| Derived context | Keep summaries and digests linked to stable source IDs. Keep selected views and excerpts ephemeral. |

**Write path.** Add a Flyway migration for an append-only session event table
and child run metadata. Anchor both to the owning session, independent of
replaceable message rows. Give events stable IDs and ordered positions per
session and run. Persist child events as they occur, before run-local state
is discarded. Commit main events and corresponding session updates together.
Retries must reuse event IDs. A failed write must surface an incomplete turn
or run, never silently claim a complete archive or repeat a tool side effect.
Compression may rewrite the working view only.

**Read path.** Keep normal chat loads bounded. When a follow-up references an
omitted turn or a digested result, resolve its source IDs in the authorized
session and load the relevant original groups before S2.5. Apply the same
budget and tool-pair checks. For example, a request for the first build error
can recover the original diagnostic after a restart without replaying the
entire build log. Return an explicit unavailable result for missing history.
Never replay tool execution to reconstruct a transcript.

**Access and lifecycle.** Enforce owner, session and run scope on reads and
writes. Preserve existing raw-history access restrictions. The parent sees
only the delegation result by default. Do not expose child transcripts through
ordinary chat history or give a child access to sibling runs. Session deletion
and applicable retention rules must cover archived events, run metadata,
derived records and associated attachments. Keep raw bodies out of metrics.

**Migration.** Preserve existing sessions. Import available originals once,
keeping summaries and digests labeled as derived. Mark legacy gaps explicitly.
Previously replaced outputs and unrecorded child runs cannot be recovered by
migration. Archive writes are independent of triage mode, including off.

## [S3] Measurement plan

### [S3.1] Capture a baseline

**Instrumentation scope.** Instrument each shadow invocation
in both main loops and the coder. Capture the last reported provider usage,
including cached tokens, against the same decision. Use one opaque turn ID
as the initial task ID and a distinct ID per invocation. Flush metadata at
turn completion through TurnMetrics to PostgreSQL and Micrometer. Extend the
existing Grafana dashboard. Leave billing, provider requests and off mode
unchanged. Verify with synthetic known totals, missing usage, projection
failure, duplicate completion and mixed main/child calls, then run the module
tests. Paired replay and enforcement remain separate increments.

Measure one decision per model invocation, including retries and tool rounds.
Use an original user turn plus all its child runs as the default task unit.
For multi-turn benchmarks, assign one task ID and define completion before
running either variant. Report main and coder separately and combine their
individual provider calls exactly once for end-to-end totals. Do not add
child usage again from a parent aggregate.

PostgreSQL records, separate from the transcript archive in S2.8. The first
table uses turn ID as task ID. The second table is planned for paired replay.

| Record | Fields and purpose |
| --- | --- |
| `context_triage_events` | Unique invocation ID, opaque session, task, turn and run IDs, timestamp, role, round, model, policy version, mode, decision, reason, target, estimated before/after tokens, omissions, excerpts and elapsed microseconds. Join actual provider input, cached input and output by invocation ID. |
| `context_triage_evaluations` | Pair ID, fixture version, variant, model settings, linked invocation IDs, completion verdict, rubric scores, instruction violations, tool counts, elapsed time, cost and pricing version. |

Scope records to their owner and apply retention and deletion rules. Exclude
prompt bodies, tool output and project paths. Use aggregate Grafana panels
by role, model, policy version and input size. Never use session IDs as labels.

### [S3.2] Calculate metrics

| Metric | Calculation |
| --- | --- |
| Estimated input reduction | `1 - sum(after) / sum(before)` across valid SELECTED and UNCHANGED requests, including unchanged traffic. |
| Activation and coverage | SELECTED / valid decisions, and valid decisions / eligible invocations. Show BLOCKED, unavailable and missing counts separately. |
| Selection overhead | P50, P95 and P99 of elapsed microseconds divided by 1,000 for milliseconds. Report missing timings. |
| Estimate calibration | Compare original-input estimates with actual provider input on the same shadow calls. Track underestimation by model and media type. |
| Task success | Completed tasks / all attempted tasks in each variant. Count errors and timeouts as failures. |
| Cost per completion | Total billed cost of all attempts, including failures and retries, divided by completed tasks. Apply the provider's rates to uncached input, cached input and output separately. |
| Tool overhead | Compare mean calls per attempted task, repeated reads, and end-to-end P95 latency across variants. |

For example, a 40K to 20K selection and a 10K unchanged request yield 40%
estimated reduction. A blocked request with a zero placeholder for after
contributes no savings. Report zero denominators as unavailable. Only actual
provider usage from replay or enforced traffic can support a cost comparison.

### [S3.3] Paired replay

1. Start with versioned fixtures from the acceptance tests. Add authorized,
   redacted historical samples stratified by role, language, tool use and
   original input size. Define long tasks using the baseline exceeding its
   role target at least once. Report legacy gaps and exclusions.
2. Freeze the same pre-answer snapshot, model version, sampling parameters,
   tool schemas and task rubric for both arms. Run A with original context
   and B with the proposed selection. Keep expected answers and future
   messages out of inputs. Repeat noisy cases using matched seeds if supported.
3. Replay recorded results only for matching tool requests. Mark divergent
   calls for review. Run new coding actions only in disposable isolated
   workspaces with fixture data. Never replay writes against live services.
4. Check builds, tests, required changes, project constraints and repeated
   reads for coding tasks. For general chat, randomize answer order and use
   a blinded rubric covering correctness, completeness and instruction
   following. Human-review a sample plus disagreements and critical failures.
5. Report paired differences with sample sizes and 95% confidence intervals
   grouped by task. Keep a held-out set for final evaluation. Missing or
   insufficient evidence pauses promotion.

### [S3.4] Proposed promotion gates

Calibrate these starting thresholds on baseline data before evaluating the
held-out set. No production threshold has been demonstrated yet.

| Stage | Proposed requirement |
| --- | --- |
| Shadow | At least 30% estimated input reduction on long tasks, P95 selection under 50 ms, no invalid batches or unexpected selection failures. |
| Replay and canary | At least 25% lower cost per completed long task, success-rate difference lower confidence bound at least -1 percentage point, and no more than 10% additional tool calls per task. |
| All stages | Zero critical instruction violations and zero invalid provider requests caused by selection. Review every blocked case before promotion. |

After enforcement exists, start with main traffic, then evaluate coder
independently. Assign sessions consistently to 5%, then 25%, then 100%
enforcement. Keep a concurrent baseline until final promotion. Review each
stage against the gates and revert the affected role to shadow or off on
regression. The current build supports only shadow and off.

## [S4] Out of scope

Changing delegation triggers, adding a routing model, vector retrieval, new
persistent task state, permission changes and UI work are separate decisions.
This feature must work even when the main agent never invokes `delegate_coder`.

## Risks

* A relevant old instruction can rank poorly. Include corrections, ambiguous
  follow-ups and topic switches in replay tests. Block rollout on lost constraints.
* Changing the prefix may reduce cache hits. Compare total task cost with the
  baseline, including repeated file reads and extra rounds.
* Estimation errors can exceed provider limits. Validate each model separately
  and disable enforcement for unsupported request types until calibrated.

## Acceptance tests

| Fixture | Required result |
| --- | --- |
| Short request without project guidance, both main loops | Identical messages and schemas. Streaming and non-streaming answers remain supported. |
| Nested targets in both coding paths | Root rules appear once. Backend rules apply only to backend files. Same-directory conflicts follow filename order. P0 always wins. |
| Scope switch, instruction edit and deletion | The next request reflects current files and scopes, even on the fast path. No project blocks persist in memory. |
| Escaping symlink, unreadable file or oversized guidance | No outside read. Enforce pauses affected work. Shadow reports the reason without changing the request. |
| Oversized direct shell output | Next round uses marked excerpts. Original tool result and stored transcript remain unchanged by selection. |
| Coder reads a file, edits it and tests twice | Every inference is evaluated. Latest verification survives. Parent sees only delegated findings. |
| Parallel tools, permission resume, wrap-up | Complete batches, unchanged IDs, original task retained, no tools reintroduced at wrap-up. |
| Chinese follow-up referring to an earlier filename | Relevant exchange outranks unrelated logs. A later user correction takes precedence. |
| Exact budget, one token over, oversized mandatory image | Boundary arithmetic includes schemas and output reserve. Impossible requests issue zero provider calls in enforce mode. |
| Concurrent owners and two coder runs | No cross-run content, mutable selection state or duplicate usage records. |
| Compression between turns | Next selection uses current memory. No excerpts are written back by triage. |
| Digest, restart and follow-up | The original tool result is retrievable by source ID. Its stored content is unchanged and recovery executes no tool. |
| Two child runs, one cancelled | Both transcripts survive restart with correct parent links and statuses. Neither leaks into ordinary chat history. |
| Write failure and retry | No duplicate events or repeated side effects. An incomplete run remains identifiable. |
| Legacy migration and deletion | Missing originals stay labeled unavailable. Cross-owner lookup fails and deletion removes the session archive. |
| Malformed batch or counter failure | Shadow preserves baseline behavior. Enforce follows the documented failure path. |

## Tasks and rollout

- [x] Merge the initial selector, three observer integrations and resolver tests.
- [x] Deploy the backend, enable both shadow flags and verify service health.
- [x] Verify live decisions for main and coder, including a confirmed delegation.
- [x] Add per-invocation correlation, usage joins and aggregate Grafana panels.
- [x] Deploy the measurement increment and verify V19 and live shadow events.
- [ ] Import the updated Grafana dashboard and verify all triage panels.
- [x] Build fixed replay fixtures and record synthetic answer outcomes and usage.
- [ ] Migrate PostgreSQL, capture main and child events before compression,
      and test recovery, idempotency, access control and deletion after restart.
- [ ] Implement sandbox-backed instruction discovery, target tracking and
      scoped refresh for both coding paths. Test precedence and budget failures.
- [ ] Extend selector coverage with property tests for determinism, order, valid
      tool groups, non-mutation and hard limits.
- [ ] Add Spring configuration, calibrated model limits and enforcement adapters.
- [ ] Run representative production-model replay and publish results against S3.4.
- [ ] Enable main enforcement on a canary after all acceptance fixtures pass,
      estimates fit the safety margin and oversized fixtures show lower input.
- [ ] Repeat shadow and canary checks for coder using
      explicit delegation fixtures. Verify actual child starts in logs.
- [ ] Compare completed tasks against baseline. Roll back the affected role to
      off if constraints disappear, invalid requests occur or repeat calls erase
      savings. Disabling selection leaves the archive and its writes intact.
