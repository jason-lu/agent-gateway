---
feature: agentscope-migration
status: done
updated: 2026-12-21
source: feat/agentscope-migration
---

# AgentScope Migration (replace the in-house agent runtime, enable multi-agent)

## [S1] Problem

`llm-core` has its own LLM stack: an OpenAI-compatible client (`LlmClient`, SSE parsing, `IdleWatchdog`), the agent loop (`ToolLoop`), an MCP client with OAuth (`dev.kualu.mcp`), and memory compaction (`MemoryCompressor`). It is expensive and error-prone to maintain. Since 2026-06, 14 of the 38 commits touching `llm-core/src/main` were bug fixes:

| Area | Fixes | Examples |
|---|---|---|
| MCP client | ~6 | pagination loops, hanging requests, insecure URLs, stdio env, non-ASCII tool names |
| Memory / summariser | ~6 | truncation, input bounding, summariser continuing the transcript, lost history |
| Streaming / usage | ~3 | SSE timeouts, stalled upstreams, usage chunk parsing |

There is a second need: **multi-agent support** (an orchestrator delegating to specialised sub-agents). Building that in-house means writing context hand-off, cancellation, per-agent usage tracking, concurrency limits, nested streaming events and per-agent tool permissions. That is the same kind of code that keeps breaking today, at a larger scale.

The decision: adopt **AgentScope Java** (`io.agentscope`, Apache-2.0, JDK 17+, v2.0.5 as of 2026-11) as the agent runtime. Migrate in stages behind a stable internal interface, with a go/no-go spike first and a runtime switch for rollback at every stage.

## [S2] Design

### [S2.1] Strategy: strangler behind an `AgentRuntime` seam

> **Revised by the P0 spike:** P1 uses the narrower `ChatModelClient` seam under an unchanged `ToolLoop`. The `AgentRuntime` seam below applies from P4 (multi-agent). See "P0 Spike Findings".

Today the web layer touches the runtime in exactly one place: `ChatService` builds a `ToolLoop` and calls `run(memory, content, images[, onDelta, onTool])`. The CLI (`ChatConsole`) does the same. That call becomes the seam.

```java
// llm-core, dev.kualu.llm.runtime
public interface AgentRuntime {
    String run(ConversationMemory memory, ChatMessage userTurn, TurnSinks sinks);
}
// TurnSinks = onDelta (Consumer<String>), onTool (Consumer<ToolEvent>), and later onAgent (S2.11)
```

- `LegacyRuntime` wraps the current `ToolLoop` unchanged.
- `AgentScopeRuntime` is the new implementation and lives in a new module (S2.2).
- The choice is made per deployment with `agent.runtime=legacy|agentscope` (env `AGENT_RUNTIME`). It defaults to `legacy` until P1 exits and flips to `agentscope` at P5.

Everything outside the runtime stays where it is and keeps working the same way: moderation (`segmentGate`, `gateOutput`), the `synchronized (session.memory())` lock, persistence, token-usage recording, and the SSE contract (`delta` / `tool` / `done` / `moderation` / `error`).

### [S2.2] Module layout and dependency isolation

New Gradle module **`llm-agentscope`** (`include("llm-core", "llm-agentscope", "cli", "web")`):

- It depends on `llm-core` plus `io.agentscope:agentscope-core` and the OpenAI-compatible model extension, all pinned through `agentscope-bom` at one exact **2.0.x** version (decided 2026-12-13; 2.1 is a later, deliberate upgrade gated by the parity suite). Anthropic/Gemini extension modules are added only when those protocols are implemented (S2.3).
- `llm-core` keeps zero framework dependencies, so `LegacyRuntime` and the parity tests are unaffected and the module stays a clean JPMS module.
- **JPMS:** If the AgentScope jars resolve as proper or automatic modules without split packages, `llm-agentscope` gets a `module-info.java`. Otherwise it is built on the classpath (no `module-info`). P0 decides which.
- **Jackson:** Spring Boot 4 ships Jackson 3. If AgentScope needs Jackson 2, both lines coexist (their package names differ: `tools.jackson` vs `com.fasterxml.jackson`). P0 confirms there is no runtime clash.
- **Reactor:** This module is the only place that subscribes to `Flux`/`Mono`. Nothing reactive leaks across the `AgentRuntime` boundary.
- `web` and `cli` both depend on `llm-agentscope`, and both move to the new runtime in P1 (decided 2026-12-13). The CLI honours the same `AGENT_RUNTIME` switch.

### [S2.3] Model mapping and provider protocol

**Now (P1): OpenAI-compatible only** (decided 2026-12-13). Every provider row is treated as OpenAI-compatible, which is what all rows are today, so there is no schema change in P1.

- `AgentScopeModelFactory` turns `(LlmProvider, model)` into AgentScope's OpenAI-compatible chat model with the provider's base URL and key. Instances are cached per `(providerId, model, updatedAt)`.
- The factory has a single `switch` on protocol from day one, so adding a protocol later means adding a case and nothing structural.
- `LlmSettingsService.listModels` keeps the in-house `GET /models`.

**Later (task PX, when Anthropic/Gemini are needed):**

- Flyway migration adds `agent.llm_providers.protocol text not null default 'openai-compatible'` with a check constraint over the supported values. Existing rows carry over as `openai-compatible`.
- The admin API and DTOs (`LlmProviderBody` / `LlmProviderResponse`) gain `protocol`, and the frontend provider form gets a protocol select.
- Add the matching AgentScope extension module and factory case. Model listing for those protocols uses the provider SDK's listing if one exists; otherwise the admin types the models in.
- The summary model (`agent.memory.summary-provider` / `summary-model`) and `LlmModerator` run single-shot completions with no agent loop. Since P3.2 they take a `ChatModelClient` and follow `AGENT_RUNTIME` like chat turns.

### [S2.4] Message and tool mapping

| In-house | AgentScope | Notes |
|---|---|---|
| `ChatMessage` (system/user/assistant/tool, `toolCalls`, `toolCallId`, `images`) | `Msg` with content blocks (text / image / tool_use / tool_result) | Two-way converter in `MsgMapper`. Images go through `ImageSource.materialize` before mapping. |
| `AgentTool` (`name`, `description`, `parametersJson`, `execute(String)`) | Toolkit tool with a JSON-schema function definition | `AgentToolAdapter` registers each `AgentTool` dynamically from the per-turn supplier snapshot (same as `ToolLoop.snapshot()`). Wrappers such as `LazyTools` (deferred schema + `LoadSchemaTool`), `McpToolAdapter`, `ExecTool`, `WebSearchTool` and the web `MemoryTools` are registered as-is, with no per-tool special cases. |
| `ToolEvent.start/end` | tool-call start/result events from `streamEvents()` | `onTool` gets the same `ToolEvent` records. The SSE `tool` payload does not change. |
| `AssistantTurn.usage` | usage carried on model responses / events | Mapped to `TokenUsage` per model round (S2.7). |

**Exact AgentScope class and method names are confirmed in P0.** The table describes the intended mapping, not verified signatures.

### [S2.5] Behaviour parity contract

These behaviours hold today and are covered by tests. `AgentScopeRuntime` must keep every one of them. Each row becomes a case in the shared parity test suite (S2.13), which runs against both runtimes.

| # | Invariant | Current owner |
|---|---|---|
| B1 | The tool policy (`ToolLoop.TOOL_POLICY`) leads the request whenever tools are offered. It is request-only and never stored in memory. | `ToolLoop.runTurn` |
| B2 | The request preamble (`【用户记忆】` block) comes after the policy and is request-only. | `ToolLoop` `requestPreamble` |
| B3 | The payload is built from `memory.context()` (folded view), never from `messages()`. | `ToolLoop` |
| B4 | With no tools offered, the `tools` field is omitted and any hallucinated tool calls are dropped. | `ToolLoop.ask` |
| B5 | Tool failures and unknown tools come back to the model as `error: ...` text. Nothing escapes the loop. | `ToolLoop.executeTool` |
| B6 | Round cap: `DEFAULT_MAX_ROUNDS = 30`. Going over raises `LlmException`. | `ToolLoop` |
| B7 | On failure mid-turn, the completed turns plus the partially streamed text are committed to memory before the exception is rethrown. | `ToolLoop.runTurn` catch |
| B8 | Memory is committed once per turn with `memory.replaceAll(...)`, in order: user turn, assistant/tool turns, final assistant. | `ToolLoop.commit` |
| B9 | The assistant message carries the usage of its own round. | `ChatMessage.assistant(..., usage)` |
| B10 | Deltas are forwarded as they arrive (no buffering to sentence boundaries). The moderation segment gate wraps `onDelta` from the outside. | `LlmClient.completeStream`, `ChatService` |
| B11 | Idle stall: a stream silent for longer than `idleTimeout` (default 90 s) aborts with `IdleWatchdog.STALL_MESSAGE`. | `IdleWatchdog` |
| B12 | `TurnTimings` records first-delta time, per-round LLM time, per-tool time and token usage for each round. | `ToolLoop` |
| B13 | User-facing error text comes from `LlmErrorMessages` (HTTP status mapped to a readable message). | `LlmErrorMessages` |
| B14 | The tool list is snapshotted once per turn. A duplicate tool name means the first entry wins, with a WARN log. | `ToolLoop.snapshot` |

Where AgentScope's own agent loop cannot express an invariant, `AgentScopeRuntime` drives the loop itself: it calls the AgentScope model and Toolkit directly and does not use `ReActAgent`. **This fallback is acceptable for P1.** The aim is to replace transport and protocol code, not to adopt every abstraction.

### [S2.6] Streaming, threading and cancellation

- SSE turns already run on a virtual thread (`SessionController`: `Thread.ofVirtual().name("chat-sse-" + id)`). `AgentScopeRuntime` subscribes to the event `Flux` and blocks that virtual thread until the stream finishes (`blockLast()`, or a subscriber plus latch). Each text delta goes to `onDelta` on arrival.
- **Idle timeout (B11):** `Flux.timeout(idleTimeout)` between events, mapped to `LlmException(IdleWatchdog.STALL_MESSAGE)`.
- **Cancellation:** if the client disconnects, the emitter callback disposes the subscription, which must close the upstream HTTP connection. P0 verifies this.
- **Errors:** provider and SDK exceptions go through `LlmErrorMessages`. Raw upstream bodies are logged at DEBUG, as today.

### [S2.7] Token usage and timings

- Each model round's usage becomes a `TokenUsage` passed to `TurnTimings.recordTokenUsage`. That keeps `ChatService.recordUsageQuietly`, `agent.token_usage_events` (V16) and `session_message_usage` (V15) unchanged.
- `TurnTimings.recordLlmRound`, `recordFirstDelta` and `recordTool` are called from event hooks in the same places as in `ToolLoop`.
- In multi-agent turns (P4), usage is also attributed to an `agentId`. See S2.11.

### [S2.8] Moderation

No change. Moderation wraps the runtime from outside: `gateInput` runs before it, the `segmentGate` wraps `onDelta`, and `gateOutput` / `applyOutputBlock` run after it. `LlmModerator` keeps its own `LlmClient` (see S2.3).

### [S2.9] Memory

- **P1–P2:** `ConversationMemory` stays the single source of truth. The AgentScope agent or loop is stateless per turn: it is seeded from `memory.context()` plus the request-only extras, and its output is committed back through B7/B8. **All framework-side compaction, long-term memory and state stores are turned off.** `MemoryCompressor` keeps running on the request path as it does now.
- **P3 (evaluation, not a commitment):** compare AgentScope auto-compaction with `MemoryCompressor` on these points:
  - non-destructive folding: `messages()` keeps the raw turns
  - the `【历史对话摘要】` marker and its invariants
  - the two-stage ladder (tool-result digest first, then the fold)
  - user questions stay recallable
  - capped summary length and bounded summariser input

  Switch only if all of them can be configured to match. Otherwise keep `MemoryCompressor`, which is still the in-house piece that pays for itself.

#### P3.1 evaluation (2026-12-14, AgentScope 2.0.5, read from source)

**Where compaction lives:** not in `agentscope-core`. Core's only "summary" is `ReActAgent.summarizing()`, which wraps up a turn that hit max iterations. `Model.getContextWindowSize()` exists but nothing in core reads it. Conversation compaction is in **`agentscope-harness`**: `ConversationCompactor` (about 840 lines), driven by `CompactionMiddleware` (`HarnessAgent` middleware), plus `ToolResultEvictionMiddleware`. The BOM's `mem0` / `memory-bailian` / `reme` modules are long-term memory backed by external services (out of scope, S3).

**How it works:** (1) non-LLM reductions: tool-call arguments truncated, and older tool results over 2,000 chars cut to a head-and-tail preview (the newest 40k tokens of tool output are protected); (2) if the message count (default 50) or token count (default window − 20k) still trips the trigger, one LLM call summarises the prefix; (3) the agent's working context is **replaced** with `[summary USER msg] + tail`. Optionally the prefix is offloaded to a session JSONL file and/or flushed to its `MEMORY.md` long-term store first.

| S2.9 criterion | Harness `ConversationCompactor` | Verdict |
|---|---|---|
| Non-destructive: `messages()` keeps raw turns | `state.contextMutable().clear(); addAll(compacted)`. Raw turns survive only in the optional JSONL offload on the harness filesystem, not in our Postgres history | **Fail** |
| `【历史对话摘要】` marker and its invariants | Fixed **USER** message named `__compaction_summary__` with a hard-coded English preamble (`buildSummaryMessage` is private static). Ours is a system message recognised by prefix; context is `[system][summary][tail]` | **Fail** (not configurable) |
| Two-stage ladder (tool digest, then fold) | Also a ladder, but stage 1 is a mechanical head/tail cut, not an LLM digest. It loses more than our `【工具结果摘要】` digests, and the summary only sees 600-char previews | **Partial** |
| User questions stay recallable | Prompt is configurable (default: intent / summary / artifacts / next steps). The cutoff only avoids splitting assistant↔tool pairs and does **not** align the tail to a `user` turn, so the tail can open mid-run | **Partial** |
| Capped summary length, bounded summariser input | No summary cap (a summary is rejected only if it stops at the provider token limit). Input is the whole prefix: user/assistant text is unabbreviated and there is no `FOLD_INPUT_CHARS` equivalent | **Fail** |

Further mismatches: token estimates are `chars / CHARS_PER_TOKEN` with no CJK weighting, which badly undercounts Chinese, and images count as minimal overhead. Ours prefers the measured `usage.promptTokens`, weights CJK at about 1 token per char and images at 850. The compactor also needs `RuntimeContext` + `MemoryFlushManager` and would pull in `agentscope-harness` (a new dependency tree) only for this.

**Decision: keep `MemoryCompressor`.** It stays in-house permanently, not as a stopgap. Ideas worth borrowing later, each optional and on its own merits:
- a free non-LLM pre-pass (head/tail cut of huge tool results) before the LLM digest
- rejecting a summary whose `finish_reason` is `length` instead of storing a truncated one

**Follow-up (P3.2):** `MemoryCompressor` calls only `complete(messages, tools, maxTokens)`, which is already on `ChatModelClient`. Retyping its supplier from `LlmClient` to `ChatModelClient` lets the summariser run on the AgentScope transport under `AGENT_RUNTIME`, so P5 can shrink `LlmClient` further. `LlmModerator` is the same shape.

### [S2.10] MCP

**P2:** replace `McpConnectionManager`, the transports and `McpSession` with AgentScope's MCP client, **only if** the P2 gap analysis shows it supports or allows injection of everything below:

| Requirement | Today |
|---|---|
| stdio servers with `mcp.json` env pass-through | `StdioTransport` |
| Streamable HTTP, session id, rebuild on 404 | `StreamableHttpTransport` |
| HTTPS enforced; insecure URLs rejected at save time | `McpServerConfig` / web validation |
| OAuth (RFC 9728/8414 discovery, PKCE, DCR, refresh) with tokens in Postgres | `dev.kualu.mcp.auth`, `McpTokenStore` |
| Request timeouts, paginated `tools/list` that stops on a blank or repeated cursor, `list_changed` refresh | `McpSession`, `McpConnectionManager` |
| Non-ASCII tool-name sanitising with no collisions | `McpToolAdapter` |
| Per-user servers (V7) | web `McpProperties` + store |

The expected gap is OAuth. In that case `McpAuth` / `OAuthMcpAuth` stay and plug in as a header or token provider, and only the transport and session layer is replaced. Any requirement AgentScope can't meet keeps the in-house component; the spec records that per row.

#### P2.1 gap analysis (2026-12-13, AgentScope 2.0.5 / MCP Java SDK 0.17.2, read from source)

AgentScope's MCP support (`io.agentscope.core.tool.mcp`, about 2.2k lines) is a thin wrapper over the official MCP Java SDK (`io.modelcontextprotocol.sdk:mcp` 0.17.2). The wrapper itself adds little beyond the SDK: `McpClientBuilder` (stdio / SSE / streamable HTTP, static headers, a per-request customizer, 120 s request and 30 s init timeouts) and a tool cache. It does **not** subscribe to `list_changed` and has **no reconnect**. So the comparison that matters is against the SDK's `McpSyncClient`.

| Requirement | SDK / AgentScope | Verdict |
|---|---|---|
| stdio + env pass-through | `StdioClientTransport`: `processBuilder.environment().putAll(env)` (same merge as our fix 0aa5ffc); stderr via `errorSink` | **Pass**, replace `StdioTransport` |
| Streamable HTTP, session id | `HttpClientStreamableHttpTransport`: `Mcp-Session-Id`, protocol versions up to 2025-11-25 (ours: 2025-06-18), optional GET server-push stream and resumable streams | **Pass**, and ahead of ours |
| Rebuild on 404 | 404 with a session → `McpTransportSessionNotFoundException`; `LifecycleInitializer` re-initializes in the background, but **the failing request is not retried** | **Partial**: wrap calls with one retry on session-not-found |
| HTTPS / insecure URLs rejected at save time | No URL policy in the SDK | **Keep ours** (`McpServerConfig` / web validation), unaffected |
| OAuth (9728/8414, PKCE, DCR, refresh), tokens in Postgres | **No OAuth client.** Bearer can be injected per request (`McpSyncHttpClientRequestCustomizer`), but a 401 surfaces only as `McpTransportException("... Status code:401, response-event:...")`, with no structured status and no `WWW-Authenticate` header, so challenge-triggered discovery can't hook in | **Gap**: keep `dev.kualu.mcp.auth`; needs either message parsing (fragile) or proactive discovery before connect |
| Request timeouts | `requestTimeout` / `initializationTimeout` per client | **Pass** |
| Paginated `tools/list`, stop on blank **or repeated** cursor | `listTools()` pages but stops only on a null/empty cursor: a server repeating its cursor loops forever (regresses 3e42fd0) | **Partial**: page manually via `listTools(cursor)` with our repeat guard |
| `list_changed` refresh | SDK: `toolsChangeConsumer`; AgentScope wrapper doesn't wire it | **Pass via SDK directly** (but see the probe results: the SDK re-lists on its own) |
| Non-ASCII tool names, no collisions | Not the SDK's concern | **Keep `McpToolAdapter`** |
| Reconnect/backoff, per-user servers (V7) | Neither has it | **Keep `McpConnectionManager`** + web store |

**Recommendation for P2.2:** use the SDK's `McpSyncClient` **directly, not AgentScope's wrapper** (the wrapper hides `list_changed` and adds nothing we need). Replace only the protocol layer: `McpSession`, `StdioTransport`, `StreamableHttpTransport`, `JsonRpc` (about 860 lines of our 2.7k). Keep `McpConnectionManager`, `McpToolAdapter`, auth, config and token stores; add three small shims (manual pagination with a repeat guard, retry-once on session-not-found, bearer via request customizer).

The OAuth 401 path is the deciding risk. Options: (a) SDK for stdio and non-OAuth HTTP servers, keep our `StreamableHttpTransport` for OAuth servers; (b) SDK everywhere, with proactive RFC 9728 discovery and 401 detected by parsing the exception message. (a) is safer; (b) deletes more code.

**Decision (2026-12-13): option (b), SDK everywhere**, but with the 401 detected on the wire instead of by parsing messages (the probe showed the message carries no status at all).

#### P2.2 probe results (`SdkMcpProbeTest`, raw SDK 0.17.2)

The probes assert each gap as it is today, so an SDK upgrade that fixes one fails its probe and says which shim can go.

| # | Probe | Observed | Shim in `SdkMcpSession` / `InterceptingTransport` |
|---|---|---|---|
| 1 | Repeated `nextCursor` | `listTools()` requests pages forever | Page by hand with `listTools(cursor)`; stop on blank/repeated cursor or 50 pages |
| 2 | 404 with a session id | The request fails ("MCP session with server terminated"); only the **next** request re-initializes | Retry once on session-gone |
| 3 | 401 + `WWW-Authenticate` | Error is `Failed to send message: DummyEvent[...]`: **no status code, no headers** | `ChallengeRecordingHttpClient` wraps the SDK's JDK `HttpClient` (via `clientBuilder`) and records 401/403 + headers. On a failed call with a fresh challenge: `McpAuth.onUnauthorized(status, headers)` then retry once. `OAuthMcpAuth` now gets the real headers (the in-house transport passed `Map.of()`) |
| 4 | Top-level schema keywords (`anyOf`, `description`) | Dropped by the SDK's `JsonSchema` record | `InterceptingTransport` keeps each tool's raw `inputSchema` from the `tools/list` response |
| 5 | Non-JSON line on stdio stdout | The SDK stops reading: the connection is dead while the process lives | **Not shimmed** (needs our own stdio reader). Spec-violating servers only; the in-house transport skipped such lines. Calls then time out. Watch for it in the trial |
| 6 | Stdio server exits | Pending call fails only after the request timeout | Watcher thread on `StdioClientTransport.awaitForExit()` closes the session at once, so pending calls fail and the manager reconnects |
| 7 | Stdio env + non-ASCII tool names | Pass | none |
| 8 | Stdio protocol versions | Offers only `2024-11-05` (HTTP offers up to `2025-11-25`) | `InterceptingTransport.protocolVersions()` returns the full list for every transport |
| 9 | `tools/list_changed` (from source) | SDK re-lists with its own unguarded paging before calling any consumer | `InterceptingTransport` removes the notification from the inbound stream and hands it to the manager's guarded refresh |

Also kept from the in-house stack: per-call deadlines (the SDK request timeout is set to 1 day and each call uses `Mono.timeout`), the insecure-URL check, the Windows `cmd.exe /c` fallback for `.cmd` launchers, stderr forwarded as `[mcp-server]` INFO lines, and client info `dev.kualu.agent`.

**Seam:** `McpConnection` (implemented by `McpSession` and `SdkMcpSession`) and `McpSessionFactory` (`legacy()` / `SdkMcpSessionFactory`) in `llm-core`. `McpConnectionManager` opens connections through the factory, and the old constructors keep the in-house stack. The switch is **`AGENT_MCP_RUNTIME=legacy|agentscope`** (web: `agent.tools.mcp.runtime`; CLI: env or `.env`), independent of `AGENT_RUNTIME` so the two can be trialled and rolled back separately. Default `legacy`.

Cost/benefit note: the MCP layer saves less than the LLM layer did. After P2.2 we still own about 1.8k of the 2.7k lines, and the bug-prone parts (OAuth, reconnect, naming) stay ours. What we gain is protocol currency (2025-11-25, server push) maintained upstream.

### [S2.11] Multi-agent (P4)

Shape: an **orchestrator agent** (the user-facing chat) can delegate to **sub-agents** declared in configuration. **The first and only sub-agent shipped in P4 is a code agent** (decided 2026-12-13):

```yaml
agent:
  sub-agents:
    - id: coder
      description: "Writes, runs and debugs code in the user's workspace; returns a summary of what it did and the result"
      system-prompt-resource: agents/coder.md
      provider: ""        # blank = the session's provider
      model: ""           # blank = the session's model
      tools: [exec]       # allowlist over the session's tool set
      max-rounds: 20
```

**Code agent specifics:**

- **Tools:** `exec` only, in the same mode the session already has. In web mode that is the user's private workspace, with the same sandbox and limits as when the orchestrator calls `exec` directly. The sub-agent gains no capability the user doesn't already have. If the session has no `exec` tool, `coder` is not offered to the orchestrator at all.
- **Prompt** (`agents/coder.md`, classpath resource next to the tool policy) covers:
  - work step by step: inspect, change, run, verify
  - keep command output short (tail and grep long output)
  - never touch anything outside the workspace
  - finish with a structured result: what changed, commands run, outcome, open issues
- **Result to orchestrator:** only that final structured summary, truncated to a cap (e.g. 8k chars). The full trace stays in the logs.
- **Task contract:** the orchestrator passes a self-contained task string. The coder does not see the chat history (isolation rule below).

**General rules (apply to all sub-agents):**

- **Limits:** delegation depth ≤ 2, at most 3 concurrent sub-agents per turn, a per-sub-agent round cap, and a wall-clock budget per turn.
- **Isolation:** each sub-agent gets a fresh context of task text plus its own system prompt. It does not see the session memory. Only its final result returns to the orchestrator.
- **Transcripts: logged only** (decided 2026-12-13). Sub-agent turns are not written to `ConversationMemory` or any store. They go to the structured log (slf4j → logstash/SLS) with `sessionId`, `owner`, `agentId` and a per-delegation `runId`: INFO for start/end and outcome, DEBUG for the full message trace. Persisting them for UI replay is a possible follow-up, not in scope.
- **Permissions:** a sub-agent's tools are the intersection of its allowlist and the session owner's tools. A sub-agent can never use a tool the user doesn't have.
- **Usage:** every round records `TokenUsage` with an `agentId`. The turn total (`done.tokenUsage`) includes all agents. `token_usage_events` gains a nullable `agent_id` column (Flyway **V17**).
- **Streaming:** only the orchestrator's text deltas reach `delta`. Sub-agent activity goes out as a new SSE event `agent` (`{agentId, phase: start|end, task, resultPreview, error}`), and sub-agent tool calls as `tool` events carrying `agentId`. The frontend renders nested activity; older frontends ignore the unknown event.
- **Moderation:** sub-agent output passes through `gateOutput` before it returns to the orchestrator (text the user sees indirectly).
- **Cancellation:** disconnecting or cancelling the orchestrator cancels its sub-agents.

### [S2.12] Configuration

| Key | Env | Default | Meaning |
|---|---|---|---|
| `llm.runtime` (spec draft said `agent.runtime`; it lives with the other `llm.*` keys) | `AGENT_RUNTIME` | `legacy` (→ `agentscope` at P5) | Backend for every LLM call in web and CLI: chat turns (S2.1), and since P3.2 the memory summariser and LLM moderation |
| `agent.tools.mcp.runtime` | `AGENT_MCP_RUNTIME` | `legacy` (→ `agentscope` at P5) | MCP client stack (S2.10, P2.2); independent of `llm.runtime` |
| `agent.sub-agents` | — | `coder` (S2.11) | Sub-agent definitions. Empty list means multi-agent is off. |
| `logging.level.dev.kualu.agentscope.SubAgentDelegation` | — | `INFO` | `DEBUG` adds the full sub-agent transcript (task, tool calls, result) to the log (P4.3) |
| `agent.multi-agent.max-depth` / `max-concurrent` / `turn-budget-seconds` | `AGENT_MULTI_AGENT_MAX_DEPTH` / `_MAX_CONCURRENT` / `_TURN_BUDGET` | 2 / 3 / 300 | Limits (S2.11) |

The existing `LLM_IDLE_TIMEOUT` and `agent.memory.*` keep their meaning under both runtimes.

### [S2.13] Tests

Following the narrow-test rules in CLAUDE.md: every phase names its exact test classes, and full-suite runs need explicit approval.

- **`AgentRuntimeContractTest`** (abstract, in `llm-core` test fixtures) holds one case per parity invariant B1–B14. It runs against a scripted fake upstream (OpenAI-compatible SSE server, same approach as `LlmClientTest`). `LegacyRuntimeContractTest` (llm-core) and `AgentScopeRuntimeContractTest` (llm-agentscope) extend it. Both must pass for P1 to exit.
- `MsgMapperTest`, `AgentToolAdapterTest`, `AgentScopeModelFactoryTest`: plain unit tests.
- CLI: `ChatConsole` wiring test covering the runtime switch (existing CLI test class extended; no new full-suite run).
- P2: MCP behaviour cases (the S2.10 table) against the existing in-process fake MCP server fixtures.
- P4: `MultiAgentRuntimeTest` covering limits, permission intersection (`coder` hidden when `exec` is absent), result truncation, usage attribution, cancellation, transcript logging (not persisted) and the `agent` SSE event. `PostgresTokenUsageStoreTest` extended for `agent_id`, plus a V17 migration test.
- Frontend: `npm run build` once per frontend change.
- UI smoke (end of P1 and P4): `AGENT_STORE=memory` + `AGENT_RUNTIME=agentscope` + `:web:bootRun`, with the frontend on `npm run dev`, driven by `playwright-cli --browser msedge`.

### [S2.14] Rollout and rollback

1. P1 merges with `agent.runtime=legacy` as the default. `agentscope` gets switched on manually in local and staging environments.
2. Flip the default to `agentscope` once the parity suite is green and smoke has run for at least a week without regressions in the error log.
3. Rollback at any point before P5 means setting `AGENT_RUNTIME=legacy`. V17 is additive with a nullable column, so it needs no down-migration.
4. P5 deletes `LegacyRuntime`, `LlmClient`'s streaming and tool path, `IdleWatchdog`, `ToolCallAccumulator`, `SseContentDeltas` and any MCP code that was replaced. The `GET /models` helper and single-shot `chat` stay if the summariser or moderator still use them.

## [S3] Out of Scope

- AgentScope Studio, A2A protocol, the AgentScope harness's `MEMORY.md` / fact-log memory, and `AgentStateStore` persistence. Session state stays in our Postgres stores.
- Rewriting moderation (`dev.kualu.llm.moderation`) or semantic memory.
- Running sub-agents as separate processes or services.
- Making the web chat path reactive (WebFlux). The runtime blocks on virtual threads.

## Risks

| Risk | Impact | Mitigation |
|---|---|---|
| A parity invariant (B1–B14) can't be expressed through `ReActAgent` | Behaviour regression | Drive the loop ourselves on top of the AgentScope model and Toolkit (S2.5 fallback) |
| JPMS or Jackson 2/3 conflict | Build or runtime failure | Isolate in `llm-agentscope`; classpath fallback; P0 gate |
| Framework churn (1.x → 2.x in about a year) | Upgrade cost | Pin through the BOM. The parity suite is the upgrade test. Upgrade deliberately, never with a floating version. |
| Upstream bugs we can't patch | Blocked fixes | Thin adapter layer so we can wrap or work around; report upstream; keep `legacy` until P5 |
| MCP OAuth gap | P2 only partly lands | Keep `dev.kualu.mcp.auth` and inject it (S2.10) |
| Reactor cancellation doesn't close upstream connections | Leaked connections and cost | P0 gate item; dispose test with the fake upstream |

## P0 Spike Findings (2026-12-13)

**Verdict: GO.** All seven criteria pass against a scripted upstream (`AgentScopeChatClientTest`, 15/15). Real-provider smoke is still open (needs a key from `llm_providers` and sends a live request).

| # | Criterion | Result | How |
|---|---|---|---|
| 1 | Builds alongside `llm-core`'s JPMS module | ✅ | AgentScope 2.0.5 jars have **no** `module-info` or `Automatic-Module-Name`, so `llm-agentscope` is a classpath module consuming `llm-core` |
| 2 | No Jackson clash inside `web` | ✅ | `web` already carried Jackson 2. The Boot BOM aligns 2.21.1 → 2.21.7; Jackson 3 (`tools.jackson`) is separate. `SseStreamIntegrationTest` boots (2/2) |
| 3 | Deltas forwarded as they arrive | ✅ | First delta surfaces while the upstream holds the rest back |
| 4 | Per-round usage | ✅ with shim | Top-level usage works. **Usage inside the finishing choice (Kimi, in-house fix `9f1fc98`) is dropped by AgentScope**: its choice DTO has no `usage` field. Fixed by `ChoiceUsageHoistingTransport`; remove when upstream handles it |
| 5 | Idle stall aborts | ✅ | `JdkHttpTransport` `streamIdleTimeout` + `responseTimeout` = our idle timeout, mapped to `IdleWatchdog.STALL_MESSAGE` |
| 6 | Cancellation closes upstream | ✅ | Requires `Flux.toStream()` + close (breaking out of `toIterable()` does **not** cancel). `JdkHttpTransport` cancels the JDK future on dispose |
| 7 | B1/B2/B7 expressible | ✅ | Trivially: `ToolLoop` is unchanged and runs over the new client (see design change). For P4, `PreReasoningEvent.setInputMessages` covers request-only messages inside `ReActAgent` |

**Design change for P1, which replaces the S2.1 seam.** The bugs were in transport, MCP and memory, not in `ToolLoop`. So P1 introduces `ChatModelClient` (`complete` / `completeStream`) in `llm-core`. `LlmClient` implements it, `ToolLoop` depends on it, and `AgentScopeChatClient` (in `llm-agentscope`) is the second implementation. B1–B9, B12 and B14 hold by construction because the loop code doesn't change. Only the client-level invariants (B10, B11, B13) need new coverage. The `AgentRuntime` seam moves to P4, where `ReActAgent` and sub-agents need it.

**Other facts the rest of the plan depends on:**

- **API names (S2.4, verified):**
  - model: `io.agentscope.core.model.Model#stream(List<Msg>, List<ToolSchema>, GenerateOptions) → Flux<ChatResponse>`
  - OpenAI-compatible model: `OpenAIChatModel.builder()` with `baseUrl`, `endpointPath`, `httpTransport`
  - messages: `Msg` with `TextBlock` / `ImageBlock(URLSource)` / `ToolUseBlock(id, name, input, rawContent, meta)` / `ToolResultBlock.of(id, name, block)` and `MsgRole.TOOL`
  - streamed tool calls are merged by `ToolCallsAccumulator`
- **URL:** AgentScope inserts `/v1` for unversioned roots. We pass `endpointPath("/chat/completions")` with our own root normalisation, so URLs are identical to `LlmClient`'s.
- **Retries / timeouts:** the bare model **does** apply `ExecutionConfig.MODEL_DEFAULTS` (3 attempts on 429/5xx/network, and a **5-minute total cap per call**). We pass `maxAttempts(1)` and no cap, for parity. Note that AgentScope's retry only fires before visible output, so turning it on later is a safe improvement. That's a product decision, not a parity requirement.
- **Dependency weight:** `agentscope-core` pulls in, at compile scope, OkHttp 5, the MCP Java SDK 0.17.2, sqlite-jdbc, tree-sitter (native), OpenTelemetry, snakeyaml and commons-compress. Only Reactor and Jackson are used on our path. P1 should try Gradle `exclude`s for sqlite and tree-sitter (verify that nothing loads them on our path).
- **Log hygiene:** cancelling a stream logs `ERROR reactor...Operators - onErrorDropped`, so every client disconnect would show an ERROR in SLS. AgentScope also logs upstream HTTP error bodies at WARN; ours are at DEBUG. P1: logback level overrides for `io.agentscope.core.model.transport` and `reactor.core.publisher.Operators`.

## Tasks

- [x] **P0 Spike** (2026-12-13): GO, see findings above. Remaining: a real-provider smoke call (manual, needs approval to use a live key).
- [x] P0 live smoke (2026-12-13): `AgentScopeLiveSmokeTest` (opt-in `LIVE_LLM=1`) against `mimo-v2.6-pro`. Both clients ran the same tool turn: tool called once, the right reply, commit order identical, usage present. AgentScope's request costs **+4 prompt tokens**, so there's a field difference the contract doesn't assert (tracked in P1.2).
- [x] P1.1 Contract suite (2026-12-13): `ChatModelClientContractTest` (41 cases from `LlmClientTest` plus the spike's cases) runs on `LlmClientContractTest` and `AgentScopeChatClientContractTest`, both 41/41. `AgentScopeChatClientTest` is trimmed to the `ToolLoop` B-checks and raw-argument round-trip. One gap found and closed: **AgentScope invents tool-call ids** (`streaming_<ms>` / `tool_call_<ms>`) when the upstream omits them. These collide within a millisecond, so the client rejects them, as `LlmClient` does. `LlmClientTest` keeps its `chat()` / `chatStream()` / `listModels` cases (not part of the interface).
- [x] P1.2 (2026-12-13): Request bodies diffed for the same tool-using input, with text and with empty assistant content. They are **identical apart from JSON key order** (`tools` after `stream`). The live +4 prompt tokens were run-to-run variation: the final round's prompt carries the model's own generated tool-call id and arguments. Nothing to align; the contract already pins every field.
- [x] P1.3 + P1.5 (2026-12-13): `LlmRuntime` + `ChatModelClientFactory` (in `llm-agentscope`) build the chat client per turn over **one shared, lazily created AgentScope transport**. A per-turn `JdkHttpTransport` would leak an HttpClient selector thread per message. The factory is closed on shutdown.
  - **web:** `llm.runtime` (`AGENT_RUNTIME`, default `legacy`, case-insensitive) is validated in `LlmSettingsService`'s constructor, so an unknown value fails startup. The runtime is logged at INFO. `clientFor` returns `ChatModelClient`; `ChatService` uses the interface. `defaultClient` / `clientForModel` (summariser, moderation) stay `LlmClient`.
  - **CLI:** `AGENT_RUNTIME` from the process env, then `.env` (same precedence as `LLM_*`). The console gets the factory client; summariser and moderator stay `LlmClient`.
  - `ChatModelClient` gained `config()` (used by the console status and service tests).
  - Tests: `LlmSettingsServiceTest` (+2), `MainRuntimeTest` (6, including a console turn over AgentScope).
- [x] P1.4 (2026-12-13): **~18 MB removed** from web/cli runtime classpaths: sqlite-jdbc (14 MB, native libs), tree-sitter + bash grammar, commons-compress, OkHttp + okio. None are referenced by `agentscope-core` / the OpenAI extension sources, except OkHttp, which only backs the unused `OkHttpTransport`. Excluded on both AgentScope edges so it reaches consumers. Kept: MCP SDK (P2), OpenTelemetry (`TracerRegistry` on the model path; web has OTel anyway), snakeyaml. Log noise silenced by level, not a global Reactor hook: `JdkHttpTransport` → ERROR (WARN carried full upstream error bodies), `reactor.core.publisher.Operators` → OFF (dropped-after-cancel errors on every client disconnect). Web: `application.yml`; CLI: new `simplelogger.properties`. **Re-check exclusions on every AgentScope upgrade.**
- [x] P1.6 (2026-12-13): End-to-end on `AGENT_RUNTIME=agentscope` with `mimo-v2.6-pro`, all passed.
  - **Web:** `AGENT_STORE=memory`, `:web:bootRun` + `npm run dev`, Playwright on Edge. Startup logs `LLM chat runtime: agentscope`.
    - **Turn 1:** "run echo via exec". 2 rounds; `exec` ran once (97 ms); the tool indicator showed completed; the streamed reply quoted the output. Usage recorded (prompt 2730 / completion 49 / reasoning 14 / cached 1280).
    - **Turn 2:** follow-up "which command did you run?" answered `echo agentscope-smoke-ok`, so assistant tool-call and tool-result history replays correctly through AgentScope. Prompt cache hit across turns (1280 cached), so the replayed prefix is stable.
    - **0 WARN/ERROR** after startup.
  - **CLI:** piped one `exec` turn into `:cli:run`; it printed the tool output and exited on EOF. (Unrelated: the local `office-mcp` stdio server fails to start, `No module named 'oss2'`, on either runtime.)
  - **P1 complete.** Next: run `agentscope` as the default in a real environment for the soak period (S2.14), then P2.
- [x] **Trial (S2.14)**, started 2026-12-13 23:04 CST, closed 2026-12-21 (see the final check below). The only environment is production (`kuanslab.com`); deployed from `feat/agentscope-migration` @ `cd56a5d` via `deploy.ps1 backend` with `AGENT_RUNTIME=agentscope` in the uploaded `.env`. Health UP; startup logged `LLM chat runtime: agentscope`; no new WARN/ERROR.
  - **Watch:** `journalctl -u agent-web` for ERROR / `UpstreamLlmException`, the `turn-timing ... endpoint=stream` lines (ttft, rounds, tokens), and token-usage stats vs. the week before.
  - **Rollback, runtime only:** on the server, set `AGENT_RUNTIME=legacy` in `/opt/personal-assistant/.env` and `sudo systemctl restart agent-web`.
  - **Rollback, full code:** restore `agent-web-1.0-SNAPSHOT.jar.pre-agentscope` and `.env.pre-agentscope` (backups of the Dec 11 release, taken before the deploy), then restart.
  - **Exit criteria:** about a week with no AgentScope-attributable errors and normal latency and usage. Then merge PR #6 and flip the default to `agentscope` (P5.1 starts the deletion countdown).
  - **Baseline at day 1** (12-13 23:50 → 12-14 23:48, PID 50055): 0 ERROR, nothing AgentScope-attributable. Non-startup WARNs: 3 × `Failure in @ExceptionHandler … handleNotFound(NoResourceFoundException)` → `HttpMediaTypeNotAcceptableException`. These are 404s for unknown paths from clients that don't accept JSON (likely scanners); a pre-existing `ApiExceptionHandler` issue, unrelated to the migration.
  - **Widened 2026-12-14 23:49 CST (P3.2, PR #10):** deployed `master` @ `f6445f8` via `deploy.ps1 backend` (PID 64565). `AGENT_RUNTIME=agentscope` now also covers the memory summariser and the LLM moderator. Health UP; startup logged `LLM chat runtime: agentscope`, memory-compress and moderation (flag mode) configured, office MCP opened on the SDK stack; only the usual startup WARNs.
    - **Watch (in addition):** `memory-compress[...]` lines (`context ... -> ...`, `tool digest applied`, any `FAILED`), and `moderation classifier timed out` / `call failed` WARNs. Moderation is in flag mode, so a failing classifier degrades quietly and shows only in these lines.
    - **Rollback, this release:** restore `agent-web-1.0-SNAPSHOT.jar.pre-p32` and `.env.pre-p32` (the 12-13 23:50 release, still on both trials), then restart. The runtime-only rollback above also returns the summariser and moderator to `LlmClient`.
    - **Exit criteria:** the P5.1 flip also waits for about a week of summariser/moderator traffic on AgentScope (around 2026-12-21).
  - **Widened 2026-12-16 19:21 CST (P4.1 + P4.2, PRs #12 and #13):** deployed `master` @ `787a99f` via `deploy.ps1 backend` (PID 28626). Health UP; startup logged `LLM chat runtime: agentscope`, `sub-agents configured: [coder] (max-depth=2, max-concurrent=3, turn-budget=300s)`, office MCP connected with 20 tools; only the usual startup WARNs (moderation flag mode, admin seed placeholder). The shutdown of the old process logged the same `NoClassDefFoundError`s as the 12-14 restart: the jar is replaced before the old JVM stops, so lazily loaded classes are missing. Pre-existing and harmless, but noisy.
    - **Effect:** every user with `exec` is offered `delegate_coder` (S2.11). The frontend doesn't render sub-agent activity yet (P4.4); a delegation shows as one long `delegate_coder` tool call.
    - **Watch (in addition):** `sub-agent start` / `sub-agent end` lines (outcome, ms), `sub-agent ... failed` WARNs, delegations ending on the turn budget, and whether turn token usage grows noticeably.
    - **Rollback, sub-agents only:** set `AGENT_RUNTIME=legacy` (also returns chat, summariser and moderator to `LlmClient`), or restore the release below. There is no dedicated off switch yet: an empty `agent.sub-agents` list needs a config change and a redeploy.
    - **Rollback, this release:** restore `agent-web-1.0-SNAPSHOT.jar.pre-p42` and `.env.pre-p42` (the 12-14 23:49 P3.2 release), then restart.
  - **Widened 2026-12-16 21:12 CST (P4.3 + P4.4, PRs #15 and #16; frontend PR #4):** backend `master` @ `4cc08db` via `deploy.ps1 backend` (PID 31300), then the frontend @ `a90f139` via `deploy.ps1 frontend`. Health UP. Flyway applied **V17** (`token usage agent id`). Startup logged `LLM chat runtime: agentscope`, `sub-agents configured: [coder]`, office MCP with 20 tools and `moji_weather` (http) with 9; the only non-startup WARN was the known SDK 405 on the optional server-push stream, with no connection lost. The live bundle contains the nested sub-agent view.
    - **Effect:** delegations now stream `agent` events and attributed sub-agent `tool` events, which the UI nests under `delegate_coder`; sub-agent tokens get their own `token_usage_events` rows (`agent_id = 'coder'`); a failed event send stops the delegation.
    - **Watch (in addition):** `sub-agent end ... outcome=error` lines, `sub-agent event not delivered, cancelling` (DEBUG, so only with the level raised), and `select agent_id, sum(total_tokens) from agent.token_usage_events where created_at > '2026-12-16 21:12+08' group by 1` for the coder's share.
    - **Rollback, this release:** restore `agent-web-1.0-SNAPSHOT.jar.pre-p44` and `.env.pre-p44` (the 12-16 19:21 P4.2 release), then restart. V17 stays: the column is nullable and the older jar never writes it. The older frontend ignores the new fields, so it needs no rollback for the backend to go back.
  - **Final check, 2026-12-21** (journal from 12-16 21:00; PID 33494 since 12-16 22:51, the PR #18 release; both switches `agentscope`): **nothing AgentScope-attributable. Trial closed.**
    - 46 turns (`turn-timing`), 0 `UpstreamLlmException`; latency normal (e.g. 20 rounds / 23 tools in 82 s). 3 `memory-compress` runs, all succeeded. No `moderation classifier` timeouts or failures.
    - 140 ERROR, all `HttpRequestMethodNotSupportedException` (GET on a POST-only path) in bursts of 7/14 between 12-19 and 12-21, logged with a full stack by `ApiExceptionHandler.handleGeneric`. Same handler issue as the scanner 404s; unrelated to the migration. Source path/client not checked (nginx access log not read).
    - 1 × `async tool-digest failed ... LLM response had no content` (12-16 23:26), on the AgentScope client. Most likely a reasoning-only reply; tool results were left unchanged as designed and the compression right after it succeeded. Watch for repeats, not a blocker.
    - Not exercised: **no sub-agent delegation** since the 12-16 deploy (0 `sub-agent start`), so the sub-agent path rests on the local UI smoke and `MultiAgentRuntimeTest`. Traffic was light.
- [x] P2.1 MCP gap analysis against the S2.10 table (recorded in S2.10: SDK `McpSyncClient` directly, protocol layer only; gaps are the OAuth 401 path, repeated-cursor paging and the 404 retry)
- [x] P2.2 SDK MCP stack behind `AGENT_MCP_RUNTIME` (option (b), S2.10): `SdkMcpProbeTest` (8 probes), `SdkMcpSessionTest` (13 behaviour cases incl. manager end-to-end), in-house MCP tests unchanged and green
- [x] P2.3 MCP trial: `AGENT_MCP_RUNTIME=agentscope` in production, closed 2026-12-21. After a clean trial, delete `McpSession` / `StdioTransport` / `StreamableHttpTransport` / `JsonRpc` with P5
  - **Started:** 2026-12-13 23:55 CST (PID 50055) on the release with PR #7's code (deployed 23:50 from `0095500`), alongside the chat trial (`AGENT_RUNTIME=agentscope`). `AGENT_MCP_RUNTIME=agentscope` is set in the server `.env` and in the local `agent/.env`, so later deploys keep it.
  - **First start:** `office` (stdio) connected through `SdkMcpSession` with 20 tools (same as on legacy). It negotiated protocol `2025-11-25`; legacy got `2025-06-18`. No errors.
  - **Watch:** connects and reconnects (`mcp server connected` / `connection lost`), tool counts, OAuth refreshes (`credentials refreshed, retrying once`), `mcp stdio server ... exited`, and office tool calls timing out with the process still alive (probe #5, the one unshimmed gap).
  - **Rollback, MCP only:** set `AGENT_MCP_RUNTIME=legacy` in `/opt/personal-assistant/.env` and `sudo systemctl restart agent-web`. Chat stays on its own switch.
  - **Rollback, full code:** restore `agent-web-1.0-SNAPSHOT.jar.pre-mcp` and `.env.pre-mcp` (the release before #7, still on the chat trial), then restart.
  - **Exit criteria:** about a week with no MCP errors attributable to the SDK and tool calls working as before. Then flip the default with P5.1.
  - **Final check, 2026-12-21** (same window as the chat trial's): no MCP errors attributable to the SDK. `office` (20 tools), `moji_weather` (9) and `github` (49) connected after every restart with unchanged tool counts; 0 `connection lost`, 0 OAuth refreshes. One `github` initialize timeout (12-17 22:00), reconnected by backoff 20 s later. The two `office exited` + `NoClassDefFoundError` WARNs (12-16 21:12, 22:51) are the known old-JVM shutdown after the jar swap. **Trial closed.**
  - **Day 1 (to 12-14 23:48):** no errors. One SDK-only WARN at 12-13 23:56: `LifecycleInitializer: Handling exception … Invalid SSE response. Status code: 405`. After initialising, the SDK opens the optional GET server-push stream; an HTTP MCP server that doesn't offer it answers 405, which the spec allows, and the session carries on. Benign. If it repeats on every connect, consider lowering that logger. Restarted on the P3.2 release (12-14 23:49); office reconnected on the SDK stack with protocol `2025-11-25`.
- [x] P3.1 Memory compaction evaluation (2026-12-14, S2.9): **keep `MemoryCompressor`.** AgentScope's compaction lives in `agentscope-harness`, and it is destructive, uses a fixed user-role summary, and has no summary cap or input bound
- [x] P3.2 (2026-12-14, PR #10): `MemoryCompressor` and `LlmModerator` take `ChatModelClient`; web (`LlmSettingsService.defaultClient` / `clientForModel`) and CLI build them through the runtime factory, so they follow `AGENT_RUNTIME`. A new contract case (`complete_interrupted_returnsPromptlyAndAbortsTheUpstream`, both clients) pins what the moderator's `Future.cancel(true)` on its single executor thread relies on. In production since 12-14 23:49 (see Trial)
- [x] P4.1 (2026-12-15): framework-free `dev.kualu.llm.agents` in `llm-core`: `SubAgentDefinition` (validated: id pattern, non-blank description/prompt, non-empty duplicate-free allowlist, `max-rounds` 1..30), `SubAgentRegistry.offeredFor(sessionTools)` (allowlist ∩ session tools in allowlist order, first-wins on duplicate names, an agent with nothing left is not offered), `MultiAgentLimits`, and `SubAgentPrompts` (classpath resources under `dev/kualu/llm/`, loaded inside the module). `agents/coder.md` prompt with the structured result (Result / Changes / Commands / Open issues). Web: `SubAgentProperties` binds `agent.sub-agents` + `agent.multi-agent.*`; `coder` ships in `application.yml`; `SubAgentRegistry` and `MultiAgentLimits` beans (a bad entry fails startup), not yet used by chat turns. CLI has no sub-agent config yet (its wiring comes with P4.2). Tests: `SubAgentRegistryTest` (10), `SubAgentPropertiesTest` (3, binds the shipped yml), `SseStreamIntegrationTest` (context boots)
- [x] P4.2 (2026-12-16): `SubAgentDelegation` (`llm-agentscope`). Each offered sub-agent is one orchestrator tool `delegate_<id>` with a single `task` string, added to the turn's tool snapshot in `ChatService`. A call runs a fresh `ReActAgent` (own prompt, intersected tools via `AgentToolBridge`, `maxIters` = `max-rounds`, no retries) through AgentScope's `SubAgentTool` (decided 2026-12-16 over a nested `ToolLoop`). The `ToolLoop` orchestrator from P1 stays, so the `AgentRuntime` seam is still not needed.
  - **Isolation:** no state store, `session_id` never passed and stripped from the result, so every delegation starts fresh and sees only the task.
  - **Result:** final text only, through `ModerationService.gateDelegated` (same checks and audit as `gateOutput`, no memory rewrite), capped at 8,000 chars. Failures, bad arguments and limits come back as `error: ...` text (B5).
  - **Limits:** one wall-clock budget per turn shared by all delegations, a per-turn concurrency semaphore (`ToolLoop` runs tools sequentially today, so it rarely bites), depth 1 because sub-agents are never offered delegate tools.
  - **Cancellation:** budget timeout or an interrupted orchestrator thread cancels the subscription; `SubAgentTool` interrupts the agent and the upstream request is aborted (tested). **Gap:** an SSE client disconnect is only noticed on the next send, so a running delegation continues until it finishes or the budget runs out (narrowed in P4.3: a failed sub-agent event send now cancels the delegation).
  - **Usage:** `UsageRecordingModel` adds each sub-agent round to the turn's `TurnTimings` (new instance method `addTokenUsage`, since sub-agent rounds run on Reactor threads), so `done.tokenUsage` and the usage stores include them. Per-agent attribution is P4.3.
  - **Runtime:** delegate tools are offered only when the session's client is `AgentScopeChatClient` (`AGENT_RUNTIME=agentscope`); under `legacy` nothing changes. CLI not wired.
  - Tests: `SubAgentDelegationTest` (7: end-to-end orchestrator → coder → exec with isolation, tool intersection, result and usage; hidden without `exec` or on legacy; gate + truncation; error texts; budget timeout aborts upstream; interrupt; concurrency), `ModerationServiceTest` (+1), `ChatServiceTest`, `ChatServiceStreamTest`, `TurnTimingsTest`, `SseStreamIntegrationTest`.
- [x] P4.3 (2026-12-16):
  - **Usage:** Flyway **V17** adds nullable `token_usage_events.agent_id`. `TurnTimings.addAgentTokenUsage(agentId, usage)` adds a sub-agent round to the turn total and keeps it per agent, without touching the orchestrator's context size (`lastPromptTokens`). `ChatService` writes one orchestrator row (`agent_id` null: total minus the sub-agent shares) plus one row per sub-agent, so all rows still sum to `done.tokenUsage` and the existing user/admin aggregates don't change. No per-agent stats API yet.
  - **SSE:** new `agent` event `{runId, agentId, phase: start|end, task, resultPreview?, error?}` (task and preview capped at 500 chars, then the usual display clip). Sub-agent tool calls go out as `tool` events with `agentId` and `runId`; both fields are omitted for orchestrator tools, so the payload is unchanged for them. `runId` is an addition to the S2.11 shape: it ties a sub-agent's tool events to its delegation when one agent runs twice in a turn. `error` is the failure text rather than a boolean.
  - **Current frontend:** `sse.ts` drops the unknown `agent` event, but it shows sub-agent `tool` events as ordinary tool calls in the reply, next to `delegate_coder`. Nesting them is P4.4.
  - **Disconnect (closes the P4.2 gap partly):** if an `agent` or sub-agent `tool` event can't be sent, the delegation cancels itself (agent interrupted, upstream aborted). A sub-agent that is mid-model-round with no tool call still runs until its next event or the budget.
  - **Transcript, logged only:** INFO `sub-agent start` / `sub-agent end` with `sessionId`, `owner`, `agentId`, `runId`, outcome, ms and result size; DEBUG `sub-agent task`, `sub-agent tool call` (name, arguments, result) and `sub-agent result`. Nothing is persisted.
  - Tests: `SubAgentDelegationTest` (9: events, attributed tool events and per-agent usage in the end-to-end case; error end event; undeliverable event cancels), `TurnTimingsTest` (+1), `TokenUsageRecordingTest` (+1: orchestrator/sub-agent row split), `PostgresTokenUsageStoreTest` (+1), `PostgresTokenUsageMigrationTest` (+1: V16 rows survive V17 as orchestrator rows), `ChatServiceStreamTest`, `SseStreamIntegrationTest`. Not covered by a test: the JSON shape of the `agent` SSE event (checked by reading; to be exercised in the P4.4 UI smoke).
- [x] P4.4 (2026-12-16):
  - **Frontend** (`frontend` repo): `sse.ts` parses the `agent` event and `tool.agentId` / `runId`. `ToolCallList` nests each sub-agent run under the `delegate_<id>` row that started it: a `coder` header with status and tool-call count, the task (collapsed to one line, expandable), the sub-agent's own tool rows, and the error text on failure. The n-th `delegate_<id>` row pairs with the n-th run of that agent, which holds because `ToolLoop` runs tools one at a time. Sub-agent tool ids are prefixed with `runId` so they can't collide with the main chat's. Still stream-only: reloading the page shows the reply but not the activity, as for ordinary tool rows. Verified with `npm run build`.
  - **`MultiAgentRuntimeTest`** (web, 1 case): the real stack end to end (`SessionController` → `ChatService` → `AgentScopeChatClient` → `SubAgentDelegation` → a fake `exec` bean) against a scripted upstream. Pins the SSE order (`tool:start` delegate → `agent:start` → `tool:start/end@coder` → `agent:end` → `tool:end` delegate → `done`), the `agent` and sub-agent `tool` JSON fields (absent `agentId`/`runId` on orchestrator tools, absent `resultPreview`/`error` where they don't apply), `done.usage` as the turn total, and the per-agent usage rows. This closes the P4.3 note about the untested `agent` JSON shape. The S2.13 cases for limits, permission intersection, truncation, cancellation and logging are covered in `SubAgentDelegationTest` (P4.2/P4.3) instead of being repeated here.
  - **UI smoke** (local, `AGENT_STORE=memory`, `AGENT_RUNTIME=agentscope`, exec on a temp workspaces root, MCP off, `mimo-v2.6-pro`, Playwright on Edge): asked in Chinese for a Python script `fib.py` printing the first 10 Fibonacci numbers, run, with the output reported. The model delegated to `coder` on its own (`sub-agent start ... taskChars=176`); `coder` made 6 `exec` calls and ended `outcome=ok` after 18 s; `fib.py` landed in `<root>/admin/`; the reply quoted the output. The page showed `delegate_coder 已完成`, the nested `coder 子任务完成 · 6 次工具调用` header, the task line and six `exec` rows. Turn total 28.5 s; tokens prompt 9,560 / completion 1,149 / cached 5,632; orchestrator context stayed at 2,030 (`ctx`), so the coder's work did not enter the main chat's context. No WARN/ERROR beyond the memory-store startup notice.
  - **P4 complete.**
- [x] P5.1 Flip the default to `agentscope`; after the soak period, delete legacy code (S2.14 step 4); update the README
  - [x] Defaults flipped (2026-12-21, `feat/p5.1-default-agentscope`): `LlmRuntime.DEFAULT`, `LlmProperties` / `McpProperties` `@DefaultValue`, and `application.yml` (`AGENT_RUNTIME` / `AGENT_MCP_RUNTIME` both default `agentscope`); `legacy` stays selectable for rollback. README lists both switches and the `llm-agentscope` module. Production already ran both switches explicitly, so the flip changes nothing there.
  - Deployed 2026-12-21 22:13 CST (`master` @ `f157448`, PID 100468; backups `*.pre-p51`). Health UP, `LLM chat runtime: agentscope`.
  - [x] Legacy code deleted (2026-12-21, `refactor/p5.1-remove-legacy-runtime`). The soak was cut short by decision: production had run on AgentScope for a week (trials above).
    - **llm-core, deleted:** `LlmClient`, `IdleWatchdog`, `ToolCallAccumulator`, `SseContentDeltas`, `SseDelta`, `ToolCallFragment`, `ChatResponses`, `TokenUsages`; the in-house MCP stack `McpSession`, `McpSessionExpiredException`, `StdioTransport`, `StreamableHttpTransport`, `JsonRpc`, `McpTransport`, and `McpSessionFactory.legacy()`. Kept and moved: `GET /models` → `ModelCatalog.list`, the stall text → `LlmErrorMessages.STALL_MESSAGE`, the HTTPS rule → `McpUrls.requireTrustedUrl`. `McpConnectionManager` now always takes a `McpSessionFactory`.
    - **Switches removed:** `LlmRuntime`, `llm.runtime` / `AGENT_RUNTIME`, `agent.tools.mcp.runtime` / `AGENT_MCP_RUNTIME`. `ChatModelClientFactory(imageSource, idleTimeout)` always builds `AgentScopeChatClient`; `McpProperties.sessionFactory()` and the CLI always use `SdkMcpSessionFactory`. A leftover value in an `.env` is ignored. The startup line `LLM chat runtime: ...` is gone.
    - **Tests:** deleted `LlmClientTest`, `LlmClientContractTest`, `McpSessionTest`, `StdioTransportTest`, `StreamableHttpTransportTest` and their fakes. `ChatModelClientContractTest` stays abstract with the AgentScope subclass. `listModels` and HTTPS cases moved to `ModelCatalogTest` / `McpUrlsTest`. Test doubles extend a small `StubChatModel` per module instead of `LlmClient`; `McpConnectionManagerTest` and `ToolLoopMcpIntegrationTest` run on a `FakeMcpConnection`. The hanging-`tools/list` case went with the JSON-RPC layer: per-call deadlines are now the SDK session's (`SdkMcpSessionTest`).
    - **Rollback** is now code-only: restore the `*.pre-p51` release on the server.
- [ ] PX (on demand) Anthropic / Gemini protocols: `protocol` column migration, admin API/DTO + frontend select, extension module + factory case (S2.3)

## 已决事项（原「待确认」）

All decided 2026-12-13:

- **Q1 Target version:** AgentScope **2.0.x**, pinned through the BOM. 2.1 is a later, deliberate upgrade gated by the parity suite.
- **Q2 Providers:** **OpenAI-compatible only** for now, so no schema change in P1. Anthropic/Gemini may come later; the factory is shaped for it and the work is parked as task PX.
- **Q3 First multi-agent use case:** a **code agent** (`coder`, `exec`-only, S2.11).
- **Q4 Sub-agent transcripts:** **logged only**, never persisted.
- **Q5 CLI:** **moves to the new runtime in P1**, together with web.

## 待确认

- None. Any new questions found in P0 are added here.

## Journey log

- 2026-12-13: Spec drafted. Motivation: maintenance cost (14 of 38 `llm-core` commits since 2026-06 were fixes, concentrated in MCP and memory) and multi-agent support. Chose a staged strangler migration over a big-bang rewrite. Memory stays in-house until it has been evaluated.
- 2026-12-13: Open questions resolved (see 已决事项): 2.0.x, OpenAI-compatible only (the `protocol` column moved out of P1 into PX, so the `agent_id` migration becomes V17), `coder` as the first sub-agent, transcripts logged only, CLI moves in P1.
- 2026-12-13: P0 spike: GO. The P1 seam is `ChatModelClient` under an unchanged `ToolLoop` (`AgentRuntime` deferred to P4). Found and handled: choice-level usage dropped by AgentScope (transport shim), default retries and 5-minute cap (disabled for parity), `/v1` URL insertion (`endpointPath`), and `toIterable` not cancelling (`toStream` + close). See P0 Spike Findings.
- 2026-12-13: P2.1 MCP gap analysis: AgentScope's MCP layer is a thin wrapper over MCP Java SDK 0.17.2, so P2.2 targets the SDK directly. Only the protocol layer (~860 lines) is replaceable; OAuth, reconnect, naming and config stay in-house. The SDK's OAuth 401 handling is the main gap.
- 2026-12-13: P2.2 done with option (b). The probes turned up three gaps the source reading missed: a 401 carries no status at all (so it is detected on the wire by a recording `HttpClient`, not by message parsing), the stdio client offers only protocol `2024-11-05`, and the SDK drops top-level schema keywords. All shimmed except a non-JSON stdout line killing a stdio connection. New independent switch `AGENT_MCP_RUNTIME` (default legacy).
- 2026-12-13: PR #7 merged; MCP trial started in production (P2.3) alongside the chat trial. The office server came up on the SDK stack with 20 tools and protocol 2025-11-25.
- 2026-12-14: P3.1: keep `MemoryCompressor`. Core has no compaction; the harness's `ConversationCompactor` fails non-destructive folding, the summary marker and the bounded summary/input criteria. Memory joins OAuth, reconnect and naming as permanently in-house. Added P3.2 (summariser and moderator onto `ChatModelClient`).
- 2026-12-14: P3.2 merged (PR #10) and deployed to production at 23:49, widening the chat trial to the summariser and moderator. Day-1 baseline of both trials: no errors; the only non-startup WARNs were scanner 404s (unrelated) and one benign MCP SDK 405 on the optional server-push stream.
- 2026-12-21: Both production trials closed with nothing AgentScope-attributable (sub-agents unexercised in production). P5.1 started: defaults flipped to `agentscope`.
- 2026-12-21: Defaults deployed; then legacy runtime, in-house MCP protocol layer and both runtime switches deleted. Migration complete apart from PX.
