---
feature: react-agent-turn-loop
status: in-progress
updated: 2026-12-28
source: docs/react-agent-turn-loop
---

# ReActAgent Turn Loop, Tool Permission Prompts, and Removing `exec`

Follow-up to [agentscope-migration.md](agentscope-migration.md). Invariant numbers B1–B14 refer to its S2.5. MCP details: [mcp-support.md](mcp-support.md).

## [S1] Problem

**Goals** (user, 2026-12-23):

1. **Permission prompts.** The user approves or denies tool calls in the main chat. Today every tool the model picks runs immediately.
2. **AgentScope owns the round limit.** On reaching it the user gets a wrap-up answer instead of an error.
3. **No `ExecTool` to maintain.** Shell access moves to a sandboxed MCP server.

**Today** there are two agent loops: our `ToolLoop` for the chat (web and CLI) and AgentScope's `ReActAgent` for sub-agents. This spec moves the chat to `ReActAgent`. `ConversationMemory`, `MemoryCompressor`, moderation and Postgres persistence stay ours (P3.1).

**What this does not do:**

- It does not reduce compression bugs: `MemoryCompressor` is untouched.
- The loop itself does not get smaller. `ToolLoop` is 195 lines of code and its replacement is about the same (S2.9). The code reduction comes from removing `ExecTool`.
- Goal 1 does not strictly need `ReActAgent`; `ToolLoop` could also wait for an answer before running a tool. The prompt UI, endpoint and storage (S2.5) are the same work either way. We use `ReActAgent` because goals 1 and 2 together make it the better base, and we end up with one loop.

## [S2] Design

### [S2.1] Shape

A new `AgentScopeTurnRunner` in **`llm-agentscope`**, called with the same arguments as `ToolLoop.run` plus a `PermissionPrompter`. Web and CLI both depend on that module, so both switch and `ToolLoop` can be deleted.

Each turn builds a fresh `ReActAgent` with no `AgentStateStore`. Our behaviour is attached at two seams: a `Model` decorator and the tool bridge.

```
ChatService / ChatConsole
  └─ AgentScopeTurnRunner.run(memory, content, images, onDelta, onTool, prompter)
       ├─ prefix = [tool policy][preamble][memory.context()]     fixed for the turn
       ├─ ReActAgent (context = this turn's messages only, maxIters = 30)
       │    ├─ TurnModel: prepends prefix, forwards deltas, records the turn
       │    └─ TurnTool × N: permission check, runs our tool, emits ToolEvents
       ├─ while the agent stops with PERMISSION_ASKING:
       │      ask the user → agent.call(confirm results)
       └─ commit once: memory.replaceAll(history + user turn + recorded turns)
```

### [S2.2] Why a `Model` decorator

| Option | Verdict |
|---|---|
| `Hook` / `PreReasoningEvent`, `ReActAgent.stream(...)` | **No.** Both are deprecated for removal since 2.0.0. (The migration spec's P0 findings suggest the hook; that advice is outdated.) |
| `streamEvents(...)` for deltas | **No.** Events go into an unbounded buffer, so tools could start before a moderation BLOCK from `onDelta` is seen. |
| `MiddlewareBase` | Supported. The fallback if R1 finds a problem. |
| **`Model` decorator** | **Yes.** `onDelta` runs inside the model stream, so an exception stops the round before any tool runs, as today. |

History cannot be passed to `call(...)`: `AgentBase.notifyPreCall` rejects `SYSTEM` messages in the input, and `memory.context()` contains the `【历史对话摘要】` system message. `TurnModel` prepends it instead, which also keeps `ConversationMemory` the only source of history.

**`TurnModel` also drops message names.** The agent signs its own messages, so they reach the wire with `"name":"assistant"`. With the name removed, the agent sends the same `messages` and `tools` as `ToolLoop`, including argument text byte for byte (R1 compares both).

**What else `TurnModel` has to do** (found in R2, each covered by a test):

- **Repeated call ids.** Some providers number their calls from zero in every round. The agent looks for results by id across the whole turn, so it would take the second `call_0` for an answered call and never run it. Repeated ids get a suffix.
- **Tool order.** AgentScope's toolkit doesn't keep the order tools were registered in. `TurnModel` sends our ordered list instead.
- **Thinking text.** AgentScope would send it back to the provider. It is dropped, as today, because some providers reject it.
- **Calls are held back until the stream ends**, so a missing id fails the round before any tool starts.

### [S2.3] Behaviour differences

Confirmed by R1 against AgentScope 2.0.5 (`ReActTurnSpikeTest`, one test per row).

| # | `ToolLoop` today | `ReActAgent` default | Decision |
|---|---|---|---|
| D1 | Tool calls in a round run one after another | In parallel, unless the tool is a `ToolBase` marked not concurrency-safe | `TurnTool` sets `concurrencySafe(false)` |
| D2 | No loop-level tool timeout | 5 minutes per tool call | Explicit config: one attempt, no cap. Tools keep their own timeouts |
| D3 | Over 30 rounds: `LlmException` | One more LLM call writes a wrap-up answer | **Use AgentScope's** (S2.4) |
| D4 | An empty final answer is returned as is | Adds a reminder and asks again, also when the answer is only whitespace | Accept. The round limit bounds it. Blank replies are not stored. A turn that ends without any text is an `LlmException` |
| D5 | `error: unknown tool 'x'` | `Tool not found: x` | Accept the new wording |
| D6 | Arguments go to the tool as sent | Checked against the JSON schema first | Accept. `LazyTools` stub schemas and empty arguments pass. Our tool must read the raw text from `ToolUseBlock.getContent()`; the parsed map loses it |
| D7 | Partial text is kept on failure (B7) | Partial text is dropped on errors | `TurnModel` records it |
| D8 | Duplicate tool name: first wins (B14) | Last wins | De-duplicate before registering |

### [S2.4] Round limit (goal 2)

`maxIters = 30`, and AgentScope's wrap-up replaces our error. This changes B6: a turn that hits the limit now succeeds. Three details need handling:

- **Swallowed failures.** `handleSummaryError` turns *any* exception in the wrap-up call into reply text. That includes our `ModerationBlockedException` and a client disconnect. `TurnModel` therefore remembers an exception thrown by `onDelta`, and the runner rethrows it after the call.
- **Failed wrap-up.** `TurnModel` remembers upstream errors the same way. Any other result marked `SUMMARY_FAILED` becomes an `LlmException`. Otherwise the user would see AgentScope's English error text as the answer.
- **The count restarts after each prompt.** Resuming calls `acting(0)`, so every answered prompt gives the turn a fresh 30 rounds. Accepted, because a person is approving each time. The 30-minute SSE timeout remains the outer bound.

### [S2.5] Permission prompts (goal 1)

**Which calls ask** (decided 2026-12-23): every MCP tool, except on servers an admin marked as trusted.

| Tool | Default |
|---|---|
| MCP tool on a trusted shared server (e.g. office) | runs |
| Any other MCP tool, including a user's own servers and the synthesised GitHub server | **asks** |
| `web_search`, memory tools, `load_tool_schema` | runs |
| `delegate_*` (sub-agents) | **asks** if the sub-agent has any tool that would ask |

- **Trust belongs to the shared config entry, not the name.** Users can redefine a shared server under the same name (`toolsExcluding`). Their version must not inherit the trust.
- **Sub-agents.** `SubAgentTool` has no handling for a permission stop, so calls inside a sub-agent can't prompt. The user approves the delegation instead, and the prompt shows the task text. Tools inside the sub-agent then run.

**How it works in AgentScope.** Main-chat tools are `TurnTool extends ToolBase`; sub-agents keep `AgentToolBridge`. This is required: plain `AgentTool`s skip permission checks entirely. `checkPermissions` returns ASK or ALLOW from our own policy. The permission context stays empty, so AgentScope's rule engine is not used and "always allow" lives only in our database.

**Flow.** The turn stays open while it waits; nothing half-finished is persisted.

1. The agent stops with `PERMISSION_ASKING`. All calls from that round that need an answer are asked together.
2. The runner calls `PermissionPrompter.ask(calls)`. Web sends an SSE event `permission` with `{requestId, timeoutSeconds, calls: [{id, name, server, tool, arguments, alwaysOffered}]}`. The arguments are never shortened: the user must see everything they approve.
3. The user answers through `POST /api/v1/sessions/{id}/permissions/{requestId}` with `{decisions: [{callId, decision: once|always|deny}]}`. Only the session's owner may answer, and only once.
4. The runner calls the agent again with `ConfirmResult`s. A denied call returns to the model as `Permission denied by user`, or says that nobody answered or could be asked.

**No free-text reason for a denial** (changed in R3). It would be user input that reaches the model without passing input moderation. The user can say why in the next message.

**Mark a server as trusted** with `"trusted": true` in its `mcp.json` entry (or `trusted: true` in an inline `agent.tools.mcp.servers` entry). Only shared servers can have it.

**A delegation can't be allowed for good**, because its tools can change later. Allowing the tools inside it has the same effect: a delegation whose tools don't ask doesn't ask either.

While a round waits, none of its calls run, including those that don't ask. Arguments are checked against the schema only after the answer, so the user can be asked about a call that is then rejected. Accepted: it should be rare, and nothing runs. Broken JSON is rejected without asking.

| Situation | Result |
|---|---|
| No answer within 5 minutes (configurable) | Denied; the turn continues |
| Client disconnects | The turn is cancelled. A heartbeat every 5 s during the wait detects this, after about 10 s |
| Non-streaming `POST /messages` | Can't ask, so denied |
| CLI | Asks on the console: `y` / `n` / `always` (until the program ends). Control characters in the arguments are shown escaped |
| Server restarts | The turn is lost, as with any restart mid-turn today |

**Storage for "always allow":** the table `agent.user_tool_grants` (V18), keyed by owner, server scope (shared or own), server and tool. Changing or deleting a user's own server clears its entries. Users can list and revoke entries in settings (`GET` / `DELETE /api/v1/settings/tool-permissions`). The table is read for every call, so an answer or a revocation counts at once, also in a running turn. If the read fails, the call asks.

**Session lock.** A turn holds `synchronized (session.memory())`, and `history()` takes the same lock. A prompt would block reloading that chat for up to 5 minutes. R3 adds a separate turn lock, so the memory lock is held only for short reads and commits. The answer endpoint takes neither.

The turn works on a copy of the memory and publishes it at the end, after output moderation. Without the copy, a reload could show or branch from a reply that moderation is about to replace. Memory compression applies its result under the turn lock, so a waiting prompt can delay the single compression thread by up to the prompt timeout. Accepted: compression is best effort.

**Sub-agent budget.** The 300 s turn budget starts when the turn's tools are built, so waiting for an answer would use it up. The clock now runs only while a sub-agent does.

**Single instance.** The answer must reach the JVM running the turn. The in-memory session locks already assume one instance.

### [S2.6] Removing `ExecTool` (goal 3)

**Why not AgentScope's `ShellCommandTool` inside the gateway:**

- It can't set environment variables, so per-user credentials and CLI config folders are lost.
- It has no output limit, and on timeout it kills only the shell, not its child processes.
- It is not a `ToolBase`, so permission prompts skip it.
- Its own documentation says it is not a sandbox.

**Replacement (decided 2026-12-23, server chosen 2026-12-27):** a shell MCP server running in a sandbox. It is our own small `shell-runner` (S2.6.1), which runs `ShellCommandTool` *inside* a container per user. There the container is the sandbox, and the runner adds what the tool lacks. Requirements:

| # | Requirement | Reason |
|---|---|---|
| E1 | Runs in its own container or VM, reached over HTTP | A stdio server is a child process on our host, which gives no isolation |
| E2 | One isolated workspace per user, with identity from the connection and never from a tool argument | The model must not be able to pick another user's workspace |
| E3 | Sees no gateway secrets, and can't reach Postgres or internal services | The model controls the commands |
| E4 | Limits on time, output, CPU, memory and disk; kills the whole process tree | What `ExecTool` does today, plus resource limits |
| E5 | Works with our MCP timeout (60 s) and output limit (3,000 characters), or both become configurable per server | `exec` allows 8,000 characters today |

**Per-user connection.** Shared `mcp.json` servers use one connection for everyone, which breaks E2. Follow the existing GitHub pattern instead: `UserMcpRegistry` synthesises a per-owner server entry with a short-lived token that identifies the owner.

#### [S2.6.1] `shell-runner`: one container per user

```
gateway ──HTTP, loopback, bearer token per user──► container of that user
                                                     shell-runner (MCP, one tool: shell)
                                                       └─ ShellCommandTool → run-limited.sh → bash
                                                     /home/agent ◄── that user's folder on the host's disk
```

**What persists.** `/home/agent` is a 2 GB filesystem of its own, in a file on the Docker host's disk (`/var/lib/agent-sandbox`). Files stay there, and so does software installed without root: `pip install`, `npm install -g`, or binaries in `~/.local/bin`. Users have no root and no `apt`; such packages are added to the image. Everything outside the home directory is read-only or temporary, so replacing the image loses nothing.

**In the image:** bash, git, Python 3, Node.js 26, a JDK 25, C/C++ build tools and common command-line tools. The runner itself needs only a JRE; the JDK is for the users' code. `pip` uses the Aliyun mirror unless the user configures another index.

**What the runner adds** (`run-limited.sh`): a cap on the output, and on timeout an end to every process the command started, including detached ones. A background process that keeps the output open doesn't block the call.

**Why not AgentScope's `DockerSandbox`** (`agentscope-harness`): the gateway itself would need access to Docker, which amounts to root on the host. On timeout it only kills the local `docker exec` client, so the command can go on running in the container (from its source, not tested).

**Host setup.** An operator runs `shell-runner/ops/sandbox.sh` as root (`setup`, `load-image`, `add`, `remove`, `list`; systemd runs `sync`). The gateway only reads the list of owner, port and token it writes, and never touches Docker.

| Concern | Setting |
|---|---|
| Escape from the container | Rootless Docker under its own OS user, `--cap-drop ALL`, `--security-opt no-new-privileges`, `--read-only`, `--tmpfs /tmp`, no Docker socket |
| CPU, memory, processes | `--cpus`, `--memory` equal to `--memory-swap`, `--pids-limit`, `--init` |
| Disk | A bind mount has no size limit of its own. Each home is a fixed-size filesystem (an image file mounted `nosuid,nodev`), so one user can't fill the disk |
| Access to the runner | Port published on `127.0.0.1` only, a random token per user, one Docker network per user |
| Outgoing network (E3) | Internet yes. Host services, private ranges, the cloud metadata address and SMTP are blocked by an nftables rule on the sandbox OS user. Without that rule the containers can reach the host's services (tested) |
| All sandboxes together | At most 10 users, 3 GB memory and 1.5 cores for everything the sandbox OS user runs, so sandboxes can't starve the gateway. Per user: 1 GB memory, 1 core, 256 processes, 2 GB disk |

Ten idle sandboxes used about 880 MB in the test, Docker included.

**Gateway side.** `AGENT_SANDBOX_USERS_FILE` points at the list; unset (the default) means nobody has a shell. `UserMcpRegistry` adds a `sandbox` server for an owner on it, like the GitHub one, with its own call timeout (330 s) and output limit (E5). The list is read on every turn, so changes need no restart. An owner's own server of the same name wins and never receives the token.

**Self-service (added 2026-12-28).** Every user may turn their own sandbox on and off, up to the limit of 10. The gateway still has no access to Docker:

1. The user clicks in the settings or on the card in the chat. The gateway writes a request (`{user, action: on|off|delete}`) to `AGENT_SANDBOX_REQUESTS_DIR`; the user always comes from the login.
2. A systemd path unit starts `sandbox.sh sync` as root. It trusts nothing in that directory: only small regular files, the three actions, and a file name that matches the user. It handles requests one by one with `add` and `remove`.
3. `status.json` next to the users file reports the limit, requests in progress, whose files exist, and why a request failed.

Turning a sandbox off keeps the files; deleting them is a separate, confirmed step. Because files of switched-off sandboxes add up, a new home is refused when the disk would have less than 8 GB left.

**How users find out.** Users without a sandbox get the tool `offer_shell_sandbox` instead of the shell. The frontend shows a card with a button for that call. A dummy `shell` tool was rejected, because the model would plan with a shell it doesn't have; a line in the system prompt would be sent with every message. The tool changes nothing itself, so the model can't turn a sandbox on. The shell arrives with the next message, because a turn's tools are fixed when it starts.

**GitHub working copies.** When the managed shell is connected and the owner has a GitHub token, `UserMcpRegistry` adds three gateway tools to the main agent. A personal override for either server suppresses them. The tools use the `mcp_sandbox_github_` prefix so the existing permission check asks for approval when enabled. The default coder allowlist still contains only the shell.

`GitHubGitTool` runs Git against a temporary bare repository on the gateway. Only network Git processes receive the GitHub authorization header. The gateway sends or receives a chunked Git bundle over the owner's shell connection. The checkout stays in the sandbox. See [setup and limits](../../../README.md#github-projects-in-the-sandbox).

**What changes with `exec` gone:**

| | |
|---|---|
| Deleted | `ExecTool`, `ExecScopeResolver`, `ExecToolProperties`, `AGENT_EXEC_*`, and their tests |
| Kept | The tool credential store and its settings page. GitHub MCP and gateway Git operations use the owner's stored token. |
| Lost unless the sandbox supports it | Stored credentials other than GitHub's, for `gcloud`, `aws` and similar (Q2) |
| Changed | `coder`: allowlist and prompt move from `exec` to the new tool names; `exec` hints in the frontend, README and tool texts |
| Needs a decision | Files in existing per-user workspaces (Q3) |
| CLI | Loses shell access unless the user adds the server to their `mcp.json` |

Old conversations that contain `exec` calls stay readable, because tool calls are stored as plain messages.

### [S2.7] Recording and committing the turn (B7, B8, B9)

`TurnModel` and `TurnTool` write to one `TurnRecorder`: assistant text, tool calls (raw argument JSON), usage and tool results. Results that never reach our tool (denied, unknown tool, invalid arguments) are read from the next round's input, and their tool events are sent then, so the user sees every call. The turn is committed once with `memory.replaceAll(...)`, also after a failure. A run that produced nothing leaves the memory untouched.

Denied results are added to the context before the round's other results, so the recorder must match results to calls by id, not by position.

**New rule, B15:** every committed tool call has a result. A call that was cut off gets `error: tool call was cancelled`.

B15 also fixes a gap in today's `ToolLoop`. It adds the assistant tool-call message to the turn *before* sending the `tool` start event. If the client has disconnected, that send throws and the turn is saved with an unanswered tool call. OpenAI-compatible providers generally reject such a request, so the session's next message may fail. The unanswered call was reproduced and fixed in R0; the provider's rejection was not tested.

### [S2.8] Threading

Deltas and tools run on Reactor threads while the SSE virtual thread waits.

- **Timings:** `TurnTimings` is thread-bound, and pooled threads don't see it. Capture the collector at the start, as `UsageRecordingModel` does. Time spent waiting for the user is recorded separately, not as LLM or tool time.
- **Lock:** a tool or callback that takes the session memory lock from a Reactor thread would deadlock. Audited in R1, none does: `MemoryTools` only use the memory store; the segment gate and `gateDelegated` only moderate and write audit rows; the SSE callbacks only send. `gateInput`, `gateOutput`, `applyOutputBlock` and the preamble run on the turn thread, outside the agent. New tools must keep to this.
- **Thread pool:** model streams and tools both run on Reactor's `boundedElastic` pool, 10 threads per CPU core by default. A delegation holds one thread while its sub-agent needs more, so many at once could stall each other. Tools therefore run on virtual threads of their own (R2).
- **Cancellation:** a failed `onTool` must end the run explicitly, because the bridge turns tool exceptions into result text. A flag is enough: the remaining tools of the round skip, and `TurnModel` refuses the next model call. No callback arrives after `run` returns: the recorder is closed first, and closing waits for a running callback.
- **Errors in tools:** Reactor doesn't deliver a `LinkageError` such as `NoClassDefFoundError`, so the turn would wait forever. `TurnTool` turns every `Throwable` into result text.

### [S2.9] Size

New-code figures are estimates.

| Part | Removed | Added |
|---|---|---|
| Loop | `ToolLoop`: 195 lines of code | about 200–300 |
| Permission prompts | none | about 300–500 backend, plus frontend dialog and settings list |
| `exec` | 563 lines including comments (`ExecTool` 416, `ExecScopeResolver` 109, properties 38), plus 415 lines of tests | about 50–100 for the per-user server entry |

The sandbox server is a new service to deploy, patch and monitor. That replaces code maintenance with operations work.

`TOOL_POLICY` (used by `ChatService`) and `DEFAULT_MAX_ROUNDS` (used by `SubAgentDefinition`) move out of `ToolLoop` before it is deleted. `ChatModelClient` stays for the summariser and `LlmModerator`.

### [S2.10] Rollout

- `llm.turn-loop=tool-loop|react-agent` (env `AGENT_TURN_LOOP`), default `tool-loop`. Prompts exist only under `react-agent`.
- `agent.tools.permissions.enabled` (env `AGENT_PERMISSIONS_ENABLED`) turns prompts off separately. `agent.tools.permissions.timeout` (env `AGENT_PERMISSIONS_TIMEOUT`) is the time to answer, 5 minutes by default.
- One week in production on `react-agent`, then flip the default, then delete `ToolLoop` and the switch.
- `exec` is deleted ahead of the sandbox (decided 2026-12-23), so there is no shell and no `coder` in any environment, web or CLI, until X2.

## [S3] Out of Scope

- Moving compression, history or persistence into AgentScope (rejected in P3.1).
- Resuming a prompt after a restart or on another device. That needs persisted agent state.
- Permission prompts inside sub-agents.
- Rules on arguments, such as "allow `git status` but not `git push`".
- Starting and stopping sandbox containers from the gateway. An operator does it.

## Risks

| Risk | Mitigation |
|---|---|
| A tool runs although it was denied, or before the user answered | Contract test per row of the S2.5 tables. R3 does not merge without them |
| A user's own server inherits a shared server's trust | Trust tied to the shared config entry; explicit test |
| Users approve everything out of habit | Trust well-known servers so prompts stay rare; show arguments in the prompt |
| One user reaches another's sandbox workspace | E2, tested with two accounts before rollout |
| Deadlock or long blocking on the session lock | Audit in R1, separate turn lock in R3 |
| An AgentScope upgrade changes loop or permission behaviour | D1–D8 and the prompt flow are each pinned by a test |

## Tasks

Each phase is its own branch and PR; frontend work is a separate PR in `frontend/`. Tests are the named classes only (CLAUDE.md rule 1).

- [x] **R0: fix today's code**
  - [x] Unanswered tool call reproduced in `ToolLoopTest` (`onTool` throws on START, and on END) and fixed (B15). The same path also stored the round's text twice; fixed too.
  - [x] `coder` sub-agent: two `exec` calls in one round did overlap (D1). Now sequential.
  - [x] `exec` is switched off in production (`AGENT_EXEC_ENABLED=false`) until the sandbox is ready. This also hides `coder`.
- [x] **R1: spike, go/no-go.** Test-only code in `llm-agentscope` against the scripted upstream. **Result: go** (`ReActTurnSpikeTest`, 19 cases; no reflection, copied class or deprecated API).
  - [x] Prefix, deltas and D1–D8 behave as described. A throwing `onDelta` stops the round before any tool runs, also in the wrap-up call.
  - [x] Ask, then resume on the same agent instance without a state store: approve, deny, and a mix in one round.
  - [x] Lock audit (S2.8).
  - **No-go** if this needs reflection, a copied framework class or a deprecated API.
- [x] **R2: runner behind the switch,** web and CLI, no prompts yet. One contract test runs against both loops (`TurnRunnerContractTest`); the differences are in `AgentScopeTurnRunnerTest`, and the full-stack delegation test runs once per loop.
  - [x] Also from R1: tool executor (S2.8); map upstream errors and missing tool-call ids to `LlmException` as `AgentScopeChatClient` does; quieten the `Toolkit` logger, which logs one INFO line per tool per turn.
- [x] **R3: permission prompts.**
  - [x] Policy, trusted-server flag, "always allow" table, SSE event, answer endpoint, turn lock, budget clock, CLI prompt. The S2.5 tables are covered by `TurnPermissionPromptTest`, `ToolPermissionServiceTest`, `PermissionPromptIntegrationTest` and `ConsolePermissionsTest`.
  - [x] Frontend: prompt in the chat, list and revoke in settings.
  - [x] Deployed 2026-12-28. The frontend goes first: an old frontend ignores the `permission` event, so the calls would be denied after the timeout.
- [ ] **R4: remove `ToolLoop`** after the trial.
- [x] **X1: sandbox server** (S2.6.1), module `shell-runner`.
  - [x] Runner, `run-limited.sh`, Dockerfile. `RunnerServerTest` uses the gateway's MCP client; `ShellToolTest` runs real commands and needs Linux.
  - [x] Image built and run with the S2.6.1 settings.
- [x] **X2: connect it.**
  - [x] `sandbox.sh`, per-owner server entry, `coder` moved over.
  - [x] Tested on a throwaway Ubuntu 26.04 (WSL2) with Docker 29.10: two accounts isolated from each other and the host, limits, image update, reboot, and full chat turns through the gateway with both loops and a scripted model.
  - [x] Set up on the real server 2026-12-28; the isolation test passed there and a shell call from the chat works.
  - [x] Self-service switch, `offer_shell_sandbox`, card in the chat. Tested on a throwaway Ubuntu 26.04 with the real gateway: request queue with hostile files, full house, full disk, reboot, and the whole flow in a browser.
  - [x] Self-service set up on the real server 2026-12-28.
  - X2 should not reach production before R3, so that main-chat shell calls ask first.
- [x] **X3: delete `ExecTool`.** Done first instead of last: there is no machine to host a sandbox yet. The `coder` definition, `AgentTool.forUser` and the credential store stay for X2.

## 待确认

The leanings below are the user's as of 2026-12-23. They are **not final**.

- **Q2:** Should stored credentials other than GitHub's be passed into the sandbox? Anything passed in is readable by the commands the model runs. *Leaning: no*, and as built nothing is passed in.
- **Q3:** Move files from existing `exec` workspaces into the sandbox, or announce a date and delete them? *Leaning: move them.* Not done yet.

## 已决事项

- 2026-12-28: Every user may turn on a sandbox, not only users an admin allowed, because registration needs an invite code.
- 2026-12-27: At most 10 sandboxes for now. The other limits in S2.6.1 are defaults at the top of `sandbox.sh`.
- 2026-12-27: Q1. Our own `shell-runner` around `ShellCommandTool`, one container per user, files and software on the server's disk.
- 2026-12-23: Production runs without `exec` until the sandbox is ready.
- 2026-12-23: Delete `ExecTool` now rather than after the sandbox trial, because no Docker host is available.
- 2026-12-23: Go ahead with `ReActAgent` for the chat, for permission prompts and its round limit.
- 2026-12-23: Remove `ExecTool`; shell access comes from a sandboxed MCP server.
- 2026-12-23: Every MCP tool asks, except on trusted servers.

## Journey log

- 2026-12-28: The sandbox image now has a JDK instead of a JRE, so users can compile and run Java, and `pip` uses the Aliyun mirror by default. `load-image` removes older images.
- 2026-12-28: R3 and the sandboxes are live. A server that can't reach Docker Hub can get an image built elsewhere from the official base images, moved with `docker save` / `docker load`.
- 2026-12-27: X2 built. Two findings from the test host: homes mounted while Docker runs are only visible to it if `/` is a shared mount (systemd's default; `setup` checks it), and restarting the firewall unit restarts all sandboxes, so it is reloaded instead.
- 2026-12-27: X1 started. Running the tool in the container answers the objections in S2.6. Trying the runner on Linux showed two bugs, both fixed: Chinese text was garbled (Tomcat reads JSON without a charset as Latin-1), and a background process holding the output blocked the call until its timeout.
- 2026-12-24: R2 done, default unchanged. A non-streaming turn still streams from the provider, so the idle timeout bounds silence instead of the whole answer.
- 2026-12-23: R1 done, go. The design held; the one surprise on the wire was the `name` field.
- 2026-12-23: First draft recommended stopping after R0, because the migration alone saves no code. An earlier outline used `PreReasoningEvent` and `stream(...)`, both deprecated for removal; replaced by a `Model` decorator.
- 2026-12-23: The user set the goals in S1, so the spec was rewritten around them. Source reading found that `ShellCommandTool` skips permission checks, that the wrap-up call swallows exceptions (including moderation blocks), and that the round count restarts after each prompt. Nothing has been run yet.
