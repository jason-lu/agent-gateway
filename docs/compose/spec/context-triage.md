---
feature: context-triage
status: in-progress
updated: 2026-12-30
source: master
---

# Context triage for chat and coding agents

## Implementation status

The first increment measures requests in both main loops and the coder model.
Set `AGENT_CONTEXT_TRIAGE_MAIN_MODE=shadow` or
`AGENT_CONTEXT_TRIAGE_CODER_MODE=shadow` independently. Other values leave the
observer off. Each prefix also accepts `INPUT_TARGET` and `TOOL_TEXT_TARGET`
in place of `MODE`. Look for `context-triage mode=shadow` in application logs.
Counts use a provisional UTF-8 size estimate. They cannot establish provider
window safety. No model input is changed.

The remaining sections describe the target behavior. Enforcement, model-specific
limits, Spring configuration, sandbox reader integration, and the durable archive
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
  Correlate using existing turn/run identifiers in logs only. Exclude prompts,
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

## [S3] Out of scope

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

- [ ] Build fixed replay fixtures and record baseline task outcomes and usage.
- [ ] Migrate PostgreSQL, capture main and child events before compression,
      and test recovery, idempotency, access control and deletion after restart.
- [ ] Implement sandbox-backed instruction discovery, target tracking and
      scoped refresh for both coding paths. Test precedence and budget failures.
- [ ] Implement core selection and property tests for determinism, order, valid
      tool groups, non-mutation and hard limits.
- [ ] Add configuration and main-loop adapters. Run both main paths in shadow.
- [ ] Enable main enforcement on a canary after all acceptance fixtures pass,
      estimates fit the safety margin and oversized fixtures show lower input.
- [ ] Add the run-local coder adapter and repeat shadow and canary checks using
      explicit delegation fixtures. Verify actual child starts in logs.
- [ ] Compare completed tasks against baseline. Roll back the affected role to
      off if constraints disappear, invalid requests occur or repeat calls erase
      savings. Disabling selection leaves the archive and its writes intact.
