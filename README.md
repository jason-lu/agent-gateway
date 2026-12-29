# agent

A modular Java LLM toolkit: shared core library, interactive CLI chat, and a Spring Boot agent gateway.

- **`llm-core`** — HTTP client + OpenAI-style `chat/completions` (full or SSE streaming)
- **`cli`** — terminal chat with multi-turn memory (`--stream` / `--no-stream`)
- **`web`** — Spring Boot gateway: JWT auth, multi-session chat, REST + SSE

## Requirements

- Java 25+
- Gradle (wrapper included)

## Modules

```
agent/
  llm-core/          # library: dev.kualu.http + dev.kualu.llm (JPMS: dev.kualu.agent)
  llm-agentscope/    # AgentScope-backed chat client, MCP SDK stack, sub-agents (classpath)
  shell-runner/      # one user's shell as an MCP server; runs only inside a sandbox container
  cli/               # terminal entry: dev.kualu.Main
  web/               # Spring Boot web gateway
  docs/compose/spec/ # feature specs
```

`llm-core` keeps `module-info.java` (`dev.kualu.agent`) for library consumers.
`cli` and `web` run on the classpath.

## Configuration

Credentials are read from **environment variables first**, then from a `.env` file in the project root (CLI / `LlmConfig.fromEnvironment`), and from Spring properties for the web module.

For the web module, admins configure any number of LLM **providers** at runtime (管理 → LLM 供应商, or `GET/POST/PUT/DELETE /api/v1/admin/llm-providers`): each one is a connection (Base URL + API key) plus the model IDs it offers, and exactly one is the **primary** — the deployment default. The primary cannot be deleted (`409`); promote another provider (`POST /api/v1/admin/llm-providers/{id}/primary`) first, which is also what releases the old one for deletion. Changes apply to the next turn without a restart; the CLI keeps using the environment only. `POST /api/v1/admin/llm-providers/models` lists the models an upstream offers (OpenAI-compatible `GET /models`) so the admin form can offer them instead of requiring manual entry.

Every user picks a concrete model in the chat window (`GET /api/v1/llm/models` lists the choices, `PUT /api/v1/llm/model` remembers the pick per account). A turn uses the (provider, model) the message names and falls back to the saved choice, then to the primary provider's default model. When no provider exists yet, the environment config above seeds one on first start, named after the model's family (`LLM_MODEL=mimo-v2.6-flash` → `Mimo`), so a fresh deployment works out of the box and the chat picker shows a vendor name rather than a placeholder. Rename it in 管理 → LLM 供应商 for the exact brand.

| Setting | Primary | Alias | Web property |
|---|---|---|---|
| Base URL | `LLM_BASE_URL` | `BASE_URL` | `llm.base-url` |
| API key | `LLM_API_KEY` | `API_KEY` | `llm.api-key` |
| Model | `LLM_MODEL` | `MODEL` | `llm.model` |
| Chat agent loop | `AGENT_TURN_LOOP` | — | `llm.turn-loop` (default `tool-loop`; `react-agent` runs chat turns on AgentScope's `ReActAgent`, on trial) |
| JWT secret | `AGENT_JWT_SECRET` | — | `agent.security.jwt-secret` (min 32 chars, required to start web) |
| JWT TTL | `AGENT_JWT_TTL` | — | `agent.security.jwt-ttl` (default `2h`, access-token lifetime) |
| Idle timeout | `AGENT_REFRESH_IDLE_TIMEOUT` | — | `agent.security.refresh-idle-timeout` (default `24h`) |
| Reset-link base URL | `AGENT_RESET_BASE_URL` | — | `agent.security.reset-base-url` (public web-UI URL for forgot-password mails; unset keeps the token paste-able only) |
| Admin user | `AGENT_ADMIN_USERNAME` / `AGENT_ADMIN_PASSWORD` | — | `agent.security.users` (first-start seed only) |
| Persistence backend | `AGENT_STORE` | — | `agent.store` (default `postgres`, or `memory`) |
| Database URL | `AGENT_DB_URL` | — | `agent.db.url` (must set `sslmode`) |
| Database user | `AGENT_DB_USERNAME` | — | `agent.db.username` (default `postgres`) |
| Database password | `AGENT_DB_PASSWORD` | — | `agent.db.password` (**no default, never in source**) |
| Memory compression | `AGENT_MEMORY_ENABLED` | — | `agent.memory.enabled` (default `true`) |
| Compression threshold (tokens) | `AGENT_MEMORY_MAX_TOKENS` | — | `agent.memory.max-tokens` (default `32000`) |
| Verbatim tail budget (tokens) | `AGENT_MEMORY_KEEP_TOKENS` | — | `agent.memory.keep-tokens` (default `4096`) |
| Summary length cap | `AGENT_MEMORY_MAX_SUMMARY_CHARS` | — | `agent.memory.max-summary-chars` (default `4000`) |
| Summary instruction | `AGENT_MEMORY_INSTRUCTION` | — | `agent.memory.instruction` (default: `summarize-instruction.txt`) |
| Summary provider | `AGENT_MEMORY_SUMMARY_PROVIDER` | — | `agent.memory.summary-provider` (default: empty → chat default model) |
| Summary model | `AGENT_MEMORY_SUMMARY_MODEL` | — | `agent.memory.summary-model` (default: empty → chat default model; set to a fast/cheap model) |
| MCP client | `AGENT_MCP_ENABLED` | — | `agent.tools.mcp.enabled` (default `true`) |
| Tool permission prompts | `AGENT_PERMISSIONS_ENABLED` | — | `agent.tools.permissions.enabled` (default `true`; only with `AGENT_TURN_LOOP=react-agent`) |
| Time to answer a prompt | `AGENT_PERMISSIONS_TIMEOUT` | — | `agent.tools.permissions.timeout` (default `5m`; no answer counts as no) |
| MCP config file | `AGENT_MCP_CONFIG` | — | `agent.tools.mcp.config` (default `./mcp.json`) |
| MCP call timeout | `AGENT_MCP_TIMEOUT` | — | `agent.tools.mcp.default-timeout-seconds` (default `60`) |
| MCP output limit | `AGENT_MCP_OUTPUT_LIMIT` | — | `agent.tools.mcp.output-limit` (default `3000`) |
| MCP tool refresh | `AGENT_MCP_REFRESH` | — | `agent.tools.mcp.refresh-seconds` (default `300`, `0` disables) |
| Web search tool | `AGENT_WEBSEARCH_ENABLED` | — | `agent.tools.websearch.enabled` (default `true`; registered only when an API key is present) |
| Web search API key | `TAVILY_API_KEY` | — | `agent.tools.websearch.api-key` (no default — get one at tavily.com) |
| Web search max results | `AGENT_WEBSEARCH_MAX_RESULTS` | — | `agent.tools.websearch.max-results` (default `5`) |
| Web search output limit | `AGENT_WEBSEARCH_OUTPUT_LIMIT` | — | `agent.tools.websearch.output-limit` (default `8000`) |
| Web search timeout | `AGENT_WEBSEARCH_TIMEOUT` | — | `agent.tools.websearch.timeout-seconds` (default `30`) |
| HTTP proxy | `AGENT_HTTP_PROXY` | — | env only; e.g. `127.0.0.1:7890` — all outbound HTTP (LLM, MCP, OAuth) goes through it |

Copy the example file and fill in real values:

```bash
cp .env.example .env
```

```bash
# .env
LLM_BASE_URL=https://api.openai.com/v1
LLM_API_KEY=your-api-key-here
LLM_MODEL=gpt-4o-mini
AGENT_JWT_SECRET=replace-with-a-long-random-secret-value
```

`.env` is gitignored. Do not commit real keys.

## Run the CLI

```bash
./gradlew run
# or
./gradlew :cli:run
```

Options:

```bash
./gradlew :cli:run --args="--stream"       # stream replies (default)
./gradlew :cli:run --args="--no-stream"    # wait for the full reply
./gradlew :cli:run --args="--help"
```

### Console commands

| Command | Action |
|---|---|
| *(any text)* | Send a chat message |
| `/stream` or `/mode` | Toggle stream ↔ full replies |
| `/status` | Show base URL, model, mode, and memory size |
| `/history` or `/memory` | Show remembered conversation turns |
| `/clear` or `/reset` | Clear conversation memory |
| `/help` | Show help |
| `/quit` / `/exit` | Leave |

The console keeps multi-turn memory in session: each message is sent with prior user/assistant turns so the model has context. `/clear` starts a fresh conversation.

### Memory compression

By default the full history is sent with every request, so long conversations grow without bound. Enable compression (on by default) to keep the payload bounded. Compression runs as a **two-stage ladder** once the context's **token occupancy** passes `max-tokens` (default 32000) — the occupancy is the newest assistant turn's measured `usage.promptTokens` (the request that call actually carried) when the upstream reports one, and falls back to a CJK-aware text estimate of the context when it does not:

1. **Tool digests first.** Every `tool` result in the context that is longer than 600 chars is condensed by a summarisation pass (one bounded call per batch of results, digest budget 400 chars each) and its content is replaced in place by a `【工具结果摘要】` digest — the `toolCallId` stays, so the tool-call pairing in the request remains valid. Conversation turns stay verbatim. When the digests alone bring the context back under `max-tokens`, nothing else is compressed. Raw tool dumps are data rather than conversation, and their raw text is the one thing compression rewrites in the stored history; user/assistant turns are never touched. Terse results (≤ 600 chars) cannot shrink and are left as-is.
2. **Conversation fold only when that is not enough.** The oldest turns are folded into a single summary message; the most recent turns that fit the `keep-tokens` budget (default 4096) stay verbatim, the cut never splits a turn and never orphans a tool result. The summary is regenerated incrementally — the previous summary plus the turns that just aged out — so the cost does not grow with the conversation. One fold request never carries more than 64000 rendered chars of turns: when the turns to fold exceed that budget, the fold absorbs the oldest slice and the remainder stays verbatim for a later pass. A run is never split — when the budget lands inside one, the run folds whole and slightly overshoots.

Other properties:

- `/history` and `GET /api/v1/sessions/{id}/messages` still show every user/assistant turn. The summary carries the `【历史对话摘要】` marker and is hidden from both.
- The summarisation input is bounded too: each folded turn is truncated before the summary prompt is built (user/assistant at 2000 chars, raw `tool` results at 240 chars, one tool call's arguments at 400 chars), so raw web-search dumps can't drown out the real questions. Already-digested tool results are passed through whole — they are bounded and dense by construction. The digest input caps each raw result at 8000 chars and splits into batches so one call never carries an unbounded dump.
- The summary body is capped at `max-summary-chars` (default 4000): the summarisation call passes the same number as `max_tokens`, and any overlong output is truncated keeping its opening heading and its closing tail — the tail carries the newest questions and the open items, so the cut drops the oldest detail first. The payload stays bounded even over very long sessions.
- Request layout: `[tool policy][system prompt][summary][recent turns]`. The tool policy (a standing system message from `tool-policy.txt`) leads the request only while tools are on offer and is never stored.
- Both stages run **after** the turn, on a background thread, so the user never waits for the summariser: the turn that crosses the threshold pays one uncompressed payload, and the next turn already sees the compressed context. Each stage is prepared and applied under the session lock; the summarisation calls run outside it. A failed digest leaves the raw tool results alone and falls through to the fold; a failed fold leaves the history untouched. The next turn retries.
- The post-digest decision ("did stage 1 already fit?") uses the text estimate rather than the measured `usage.promptTokens`, because the measurement describes the request that ran *before* the digests shrank anything.

The summarisation prompts live in their own files so they can be tuned without touching code:
`llm-core/src/main/resources/dev/kualu/llm/memory/summarize-instruction.txt` (conversation fold, override with `AGENT_MEMORY_INSTRUCTION` / `agent.memory.instruction`) and `tool-digest-instruction.txt` (tool digests).

Logs (slf4j; `web` uses logback, `cli` prints to stderr via `slf4j-simple`):

| Event | Level |
|---|---|
| Conversation fold succeeded (`context 24 msgs/~12k tok -> 6 msgs/~2k tok (folded 14 turns, …)`) | `INFO` |
| Tool digest applied (`tool digest applied to 12 result(s) (96000 -> 3100 chars, 2 batches)`) | `INFO` |
| Summarisation failed, history unchanged | `WARN` |
| Skipped (no legal cut point) | `DEBUG` |
| Thresholds loaded at startup | `INFO` |

Thresholds are validated at startup: `keep-tokens >= 1` and `max-tokens > keep-tokens`, otherwise the process refuses to start.

### Turn timing (web)

Every request through `SessionController` emits one `turn-timing` INFO line with the per-segment cost of that turn:

```
turn-timing endpoint=send session=<id> total=2280ms load=120ms(sql=15,decode=105,chars=2150400,count=340) list=- compress=skipped(0ms,summaryChars=0) llm=1800ms(ttft=450ms,rounds=2) tools=61000ms(count=2:web_search=45000,mcp_fetch=16000) persist=340ms(encode=120,write=220,chars=2252800)
```

Segments that did not run print as `-`. Payload sizes are in characters (JSON length), not bytes. `tools` is the wall time of tool executions between model rounds (built-in/MCP), aggregated per tool name — the gap between `total` and the segment sum is usually tools plus per-tool overhead. The same segments are recorded into Micrometer (`agent.turn.total|load|list|compress|llm|llm.ttft|tools|persist` timers, `agent.turn.tool` per tool name, `agent.turn.payload.read|write`, `agent.turn.messages`, `agent.turn.llm.rounds`, `agent.turn.tools.count` summaries) — tagged by `endpoint` (and `tool`) only, never by session. Metrics are served at `/actuator/metrics` and health at `/actuator/health`; `/actuator/**` (except health) requires the `ADMIN` role.

Only the exact command names above are intercepted. Everything else is chat input — including absolute paths (`/usr/lib/jvm/jdk-21.0.5+11/bin/java`), fractions (`1/2`), and other text that contains `/`.

## Tools

The model calls tools through OpenAI-style function calling. Tool rounds run inside the turn and the results feed back to the model automatically. Unknown tool names and failing tools are returned to the model as error text instead of aborting the turn.

**Shell** — users can get a shell in a sandbox: one container per user, whose files and installed software stay on the server's disk. The image has Python, Node.js, a JDK, C/C++ build tools and git. An operator sets it up with `shell-runner/ops/sandbox.sh` and points `AGENT_SANDBOX_USERS_FILE` at the users file it writes. Those users get the tool `mcp_sandbox_shell` and the `coder` sub-agent; without the setting nobody has a shell. With `AGENT_SANDBOX_REQUESTS_DIR` users can turn their own sandbox on and off (设置 → Shell 沙箱), and the model gets the tool `offer_shell_sandbox` for users without one: it shows a card with a button in the chat, and only the user can click it. The gateway never touches Docker; it leaves a request that `sandbox.sh sync` checks and carries out. The former `exec` tool is gone, and the `AGENT_EXEC_*` / `agent.tools.exec.*` settings no longer have any effect.

Setting up the sandboxes on a Linux server with systemd and Docker (tested on Ubuntu 26.04):

```bash
# 1. Build the image, here or on another machine (then move it with docker save / docker load).
./gradlew :shell-runner:installDist
docker build -f shell-runner/docker/Dockerfile -t agent-shell:1 shell-runner

# 2. On the server, as root. GROUP is the group the gateway runs as; it must not have Docker access.
install -m 755 shell-runner/ops/sandbox.sh /usr/local/sbin/sandbox.sh
sandbox.sh setup GROUP
sandbox.sh load-image agent-shell:1

# 3. Give a user a sandbox, or let users do it themselves (AGENT_SANDBOX_REQUESTS_DIR).
sandbox.sh add USER
sandbox.sh list
```

- **Limits:** 10 sandboxes, each with 2 GB of disk, 1 GB of memory and 1 core; 3 GB and 1.5 cores for all together. They are at the top of `sandbox.sh`.
- **Updating:** `load-image` with a newer image restarts the sandboxes and keeps the files. For a newer `sandbox.sh`, install it and run `setup` again; running sandboxes keep running.
- **Files:** `/var/lib/agent-sandbox`, one disk image per user, named after a hash of the login name. Nothing backs them up, so include that directory in the server's backup. `sandbox.sh remove USER` keeps the files; `--delete-files` deletes them.
- **`docker ps` shows no sandboxes:** they run in the separate rootless Docker of the OS user `sandbox`. Use `sandbox.sh list`.

### Tool credentials (web)

Each user can bind their own secrets under 设置 → 工具凭据 (`/api/v1/settings/tool-env`). Only the GitHub token is used at the moment:

- Binding `GH_TOKEN` (or `GITHUB_TOKEN`) synthesizes a personal `github` MCP server (`mcp_github_*` tools) authenticated with that token — unless the user defines their own `github` server under 设置 → MCP 服务器. A shared `mcp.json` github server is not recommended: a deployment-level token gives every user the same GitHub identity.
- Keys are validated: upper-case env names only, and managed variables (`PATH`, `HOME`, CLI config locations, loader/interpreter overrides) cannot be set.

### GitHub projects in the sandbox

Bind a GitHub token under 设置 → 工具凭据 and enable 设置 → Shell 沙箱. Once the managed shell connects, start a new turn. For example, ask “Clone alice/demo into my sandbox and run its tests.” A personal MCP server named `github` or `sandbox`, even if disabled, suppresses these gateway tools.

The agent prefers GitHub MCP for remote tasks such as reading issues and opening pull requests. For a working copy, the main agent has three additional tools. Each takes a GitHub `owner` and `repo` without the URL or `.git` suffix.

| Tool | Branch and behavior |
| --- | --- |
| `mcp_sandbox_github_clone` | Clones one branch with its history. Defaults to the remote default branch. Refuses an existing destination. |
| `mcp_sandbox_github_pull` | Fast-forwards a clean checkout. An optional `branch` must match the current branch. |
| `mcp_sandbox_github_push` | Publishes committed changes on explicit request. Specify the current `branch`. Can create a new branch and never force-pushes. |

Projects persist at `/home/agent/projects/<owner>/<repo>` in Docker, backed by `/var/lib/agent-sandbox/homes/<disk-id>/projects/<owner>/<repo>` on the host. Keep the original GitHub HTTPS origin for pull and push. Turning the sandbox off preserves the checkout.

**Operator requirements** include Git on the gateway service's PATH, HTTPS access to github.com and temporary disk space for a bare repository and bundle. The gateway authenticates with the user's token and transfers Git bundles through the existing shell connection. The shell receives no GitHub token. Each bundle is limited to 64 MiB. The gateway may fetch the full branch history before it checks that limit.

## Web search

The model can search the web through the `web_search` tool, backed by the [Tavily](https://tavily.com) search API. Both the CLI and the web gateway expose it, and like every tool its rounds run inside the turn.

- Set `TAVILY_API_KEY` (or `agent.tools.websearch.api-key`) — without a key the tool is simply not registered, so the model never sees it.
- One call returns a short generated answer (when Tavily provides one) plus top results with title, url, snippet and score. The tool description asks the model to quote result urls when the answer depends on them.
- Arguments: `query` (required), plus optional `max_results` (1-10), `topic` (`general`/`news`), `search_depth` (`basic`/`advanced` — advanced costs more credits), and `time_range` (`day`/`week`/`month`/`year`).
- Output is truncated to the configured limit (default 8000 characters). Bad arguments and API failures return as error text so the model can retry or tell the user.
- Outbound requests honour `AGENT_HTTP_PROXY`, same as the LLM and MCP traffic.
- Disable with `AGENT_WEBSEARCH_ENABLED=false` (CLI) or `agent.tools.websearch.enabled=false` (web).

## MCP tools

The model can also call tools from [MCP](https://modelcontextprotocol.io) servers — local stdio processes (like `docker run -i --rm ghcr.io/github/github-mcp-server`) and remote Streamable HTTP endpoints (like the hosted GitHub MCP server at `https://api.githubcopilot.com/mcp/`).

The primary configuration is the ecosystem-standard **`mcp.json`** (Claude Desktop / VS Code shape), read from `./mcp.json` by default (`AGENT_MCP_CONFIG` changes the path):

```json
{
  "mcpServers": {
    "github": {
      "type": "http",
      "url": "https://api.githubcopilot.com/mcp/",
      "headers": { "Authorization": "Bearer ${GITHUB_PAT}" }
    },
    "playwright": {
      "command": "npx",
      "args": ["@playwright/mcp@latest"],
      "env": { "PLAYWRIGHT_BROWSER": "chromium" }
    }
  }
}
```

- The top-level key may be `mcpServers` or `servers`; entries with `command` are stdio, entries with `type: "http"` (or `url`) are remote. The legacy `type: "sse"` transport is rejected at load time.
- Strings support `${ENV}` placeholders (read from the process environment or the project `.env`; and VS Code-style `${input:id}`, read from `INPUT_ID`); an unresolved placeholder fails startup instead of leaking the template to the wire.
- The web gateway additionally accepts inline `agent.tools.mcp.servers` entries in `application.yml` as a deployment-level override layer (same-named entries win over `mcp.json`).

**Authentication for remote servers** (both are supported):

- **Static headers** — any `headers` map (e.g. a GitHub PAT as `Authorization: Bearer …`). This is the `mcp.json` shape used by VS Code for token-based access.
- **OAuth** — servers without headers (or `auth: "oauth"`) log in interactively: the system browser opens for an authorization-code + PKCE flow with a loopback redirect (`http://127.0.0.1:<port>/callback`), with the device-code grant as fallback on headless hosts. Refresh tokens are persisted (`<user.home>/.personal-assistant/mcp-tokens.json` by default, `agent.mcp_tokens` when `agent.store=postgres`), so a restart does not need a fresh login. A pre-registered client id can be supplied by the operator; otherwise dynamic client registration (RFC 7591) is used.

Tools are discovered at startup and refreshed on `notifications/tools/list_changed` and periodically; a dropped connection is retried with capped exponential backoff. Each tool is exposed to the model as `mcp_<server>_<tool>` (the original name is used when calling the server). Tool results are truncated to the output limit and failures come back to the model as `error: …` text instead of aborting the turn.

**Permission prompts** — with `AGENT_TURN_LOOP=react-agent`, the user is asked before an MCP tool runs: once, always or no. "Always" is stored per account and can be revoked under 设置 → 工具授权. Add `"trusted": true` to a server in `mcp.json` to let its tools run without asking. A user's own servers can't be trusted this way. The non-streaming endpoint can't ask, so there such calls are denied. Delegating to a sub-agent asks once for everything the sub-agent does.

**Per-user servers** — web users can also add their own MCP servers under 头像菜单 → 设置 → MCP 服务器 (`/api/v1/settings/mcp-servers`), stored per account in `agent.user_mcp_servers` (or in memory with `agent.store=memory`). Credentials are personal and never leave the owner's tool set; the API only ever returns them masked (`••••••••` — resubmit the mask to keep a stored value, clear a field to drop the key). User-defined HTTP servers authenticate with static headers only (no OAuth — that flow opens a browser on the host and stays an operator concern). Only HTTP servers can be added here; stdio servers belong in the operator's `mcp.json`. A user server with the same name as a `mcp.json` entry overrides it for that user's turns only.

> **Security note:** MCP servers are third-party code. A stdio server runs as a **local child process** (it can do anything the gateway's OS user can) and a remote server receives **your credentials** — configure only servers you trust. Remote URLs are forced to HTTPS (loopback excepted) so tokens never cross the network in plaintext. Tool results are untrusted input to the model (prompt-injection surface). Keep `mcp.json` files with secrets out of version control.

## Content moderation

User input and model output are both checked before they reach the model or the screen: a lexicon fast path (Aho-Corasick + variant folding: NFKC, traditional→simplified, confusables, separator stripping) plus an optional LLM classifier on a flash-tier model. Findings are classified into the closed categories in `docs/compose/spec/content-moderation.md` (violence, national-security, hate/anti-humanity, crime, fraud, self-harm, abuse) and disposed by severity: HIGH/MEDIUM block, LOW redacts (spans masked to `***`), and the classifier's unsure verdicts are recorded for review instead of blocked.

| Key | Env | Default | Notes |
|---|---|---|---|
| `agent.moderation.enabled` | `AGENT_MODERATION_ENABLED` | `true` (web) / `false` (CLI) | Master switch |
| `agent.moderation.mode` | `AGENT_MODERATION_MODE` | `block` | `flag` = gray release: audit only, nothing intercepted |
| `agent.moderation.lexicon-path` | `AGENT_MODERATION_LEXICON_PATH` | `classpath:moderation/lexicon.json` | File paths hot-reload on change |
| `agent.moderation.llm.enabled` | `AGENT_MODERATION_LLM_ENABLED` | `true` | L2 classifier |
| `agent.moderation.llm.provider` / `.model` | `AGENT_MODERATION_LLM_PROVIDER` / `_MODEL` | empty → default chat model | **Prefer a flash-tier model** (e.g. `mimo-v2.6-flash`) |
| `agent.moderation.llm.timeout-ms` | `AGENT_MODERATION_LLM_TIMEOUT_MS` | `800` | Timeout degrades to the lexicon verdict |

**Gray-release path:** the bundled lexicon (`llm-core/src/main/resources/moderation/lexicon.json`) is a *skeleton* — placeholder terms only. Ship with `AGENT_MODERATION_MODE=flag`, let `agent.moderation_events` collect findings, triage them in the admin review queue (`GET /api/v1/admin/moderation/events`, `POST .../events/{id}/review` with `override=CONFIRM|NONE`), export the labels (`GET .../events/export?kind=confirm|none`), fold them into an ops-owned lexicon file (outside the repo, hot-reloaded), then switch to `mode=block` once the false-positive rate settles.

Blocked turns never enter conversation history or the model (the turn is replaced by a placeholder); blocked replies are replaced by a standard refusal. The audit log stores only a masked excerpt and a hash — never the raw violating text. Review APIs require the `ADMIN` role.

> **Security note:** moderation is a compliance layer, not a security boundary. The lexicon is ops-maintained data, not code; keep the classifier on a cheap model so it stays off the chat model's critical path. The refusal wording never names the rule or term — probing defenses is a real risk.

## Run the web gateway

```bash
export AGENT_JWT_SECRET='replace-with-a-long-random-secret-value'
./gradlew :web:bootRun
# or
./gradlew :web:bootJar
java -jar web/build/libs/agent-web-1.0-SNAPSHOT.jar
```

Default bind: `http://127.0.0.1:8080` (`SERVER_PORT` / `server.port`).
Health and login are public; all other `/api/v1/**` routes require a Bearer JWT.

> **Security note:** put TLS and network controls in front of this service before exposing it beyond localhost. Change the default admin password. The JWT secret must come from the environment or a secret store.

### Auth

```bash
curl -s http://127.0.0.1:8080/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"change-me"}'
```

Response:

```json
{ "token": "<jwt>", "tokenType": "Bearer", "expiresIn": 7200, "refreshToken": "<opaque>" }
```

Sessions are server-side (one row per login in `agent.refresh_tokens`). The access JWT is bound to its session via a `sid` claim and expires after `AGENT_JWT_TTL`; the session itself only expires after `AGENT_REFRESH_IDLE_TIMEOUT` (default `24h`) without any authenticated request — refreshing the pair counts as activity, `logout` revokes immediately.

Users and roles are configured under `agent.security.users` (see `web/src/main/resources/application.yml`).
Roles: `USER` (sessions/chat), `ADMIN` (adds `GET /api/v1/admin/users`).

Change your own password (requires a Bearer token):

```bash
curl -s -X POST http://127.0.0.1:8080/api/v1/auth/change-password \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"currentPassword":"old-password","newPassword":"at-least-8-chars"}'
```

New passwords need at least 8 characters; a wrong `currentPassword` is `400`. The current session keeps working until it goes idle (`agent.security.refresh-idle-timeout`) or is revoked with `POST /api/v1/auth/logout` — only future logins use the new password. With `agent.store=memory` the change lasts until restart; with `agent.store=postgres` it is written to `agent.users` and survives restarts.

Forgot password (no session needed): `POST /api/v1/auth/forgot-password` with `{"username":"..."}` mails a single-use reset token to the address bound to that account — registration copies it from the invite code — and `POST /api/v1/auth/reset-password` with `{"token":"...","newPassword":"..."}` sets the new password and revokes every login session of that account. Tokens expire after 30 minutes; the endpoint answers `204` whether or not the account exists. Set `AGENT_RESET_BASE_URL` to the public web-UI URL so the mail carries a clickable link; otherwise the mail shows the token for manual entry on the reset page. Accounts without a bound address (config-seeded ones) are not reachable this way.

### API

| Method | Path | Auth | Description |
|---|---|---|---|
| GET | `/api/v1/health` | public | `{status, llmConfigured}` |
| POST | `/api/v1/auth/login` | public | Issue access + refresh token pair |
| POST | `/api/v1/auth/refresh` | public | `{refreshToken}` → rotated pair (401 when idle/unknown) |
| POST | `/api/v1/auth/logout` | public | `{refreshToken}` → `204`, revokes the session |
| POST | `/api/v1/auth/register` | public | Invite-code registration `{inviteCode, username, password}` → login pair; binds the invite's email to the account |
| POST | `/api/v1/auth/invite-preview` | public | `{inviteCode}` → `{email}` the code would bind at registration |
| POST | `/api/v1/auth/forgot-password` | public | `{username}` → `204`; mails a single-use reset token to the bound address (same `204` for unknown accounts) |
| POST | `/api/v1/auth/reset-password` | public | `{token, newPassword}` → `204`; replaces the password and revokes every session |
| POST | `/api/v1/auth/change-password` | USER | `{currentPassword, newPassword}` → `204` |
| GET | `/api/v1/sessions` | USER | List your sessions |
| POST | `/api/v1/sessions` | USER | Create session `{systemPrompt?}` |
| GET | `/api/v1/sessions/{id}` | USER | Session metadata |
| DELETE | `/api/v1/sessions/{id}` | USER | Delete session |
| GET | `/api/v1/sessions/{id}/messages` | USER | Message history |
| GET | `/api/v1/sessions/{id}/messages/raw` | ADMIN | Raw message log (debug JSON export) |
| GET | `/api/v1/sessions/{id}/context-stats` | USER | Estimated token breakdown of the context (prompts / history / tool calls / skill / MCP definitions) |
| GET | `/api/v1/sessions/{id}/images/{imageId}` | USER | Stored message image (raw bytes) |
| POST | `/api/v1/sessions/{id}/permissions/{requestId}` | USER | Answer a permission prompt: `{decisions: [{callId, decision: once\|always\|deny}]}` |
| GET, DELETE | `/api/v1/settings/tool-permissions` | USER | Tools you always allow; delete one with `?scope=&server=&tool=` |
| GET, PUT, DELETE | `/api/v1/settings/sandbox` | USER | Own shell sandbox: state, `{enabled}` turns it on or off, DELETE also removes its files. Changes answer 202; `state` is `pending` until they are done |
| POST | `/api/v1/sessions/{id}/messages` | USER | `{content, images?, providerId?, model?}` → `{reply}` |
| POST | `/api/v1/sessions/{id}/messages/stream` | USER | `{content, images?, providerId?, model?}` → SSE stream |
| GET | `/api/v1/llm/models` | USER | Model picker: `{models, defaultChoice, selected}` |
| PUT | `/api/v1/llm/model` | USER | Remember the caller's model choice `{providerId, model}` |
| GET | `/api/v1/admin/users` | ADMIN | List configured users |
| GET | `/api/v1/admin/llm-providers` | ADMIN | List providers (API keys masked) |
| POST | `/api/v1/admin/llm-providers` | ADMIN | Create provider `{name, baseUrl, apiKey, models, defaultModel}` (first one is primary) |
| PUT | `/api/v1/admin/llm-providers/{id}` | ADMIN | Update provider fields (mask/blank `apiKey` keeps the stored key) |
| DELETE | `/api/v1/admin/llm-providers/{id}` | ADMIN | Delete provider (`409` while it is the primary) |
| POST | `/api/v1/admin/llm-providers/{id}/primary` | ADMIN | Make this provider the primary default |
| POST | `/api/v1/admin/llm-providers/models` | ADMIN | Probe a draft connection's models `{id?, baseUrl?, apiKey?}` |
| GET | `/api/v1/admin/moderation/events` | ADMIN | Moderation audit page (`?reviewed=&needsReview=&page=&size=`) |
| GET | `/api/v1/admin/moderation/events/export` | ADMIN | Reviewed samples (`?kind=confirm` true positives / `?kind=none` false kills) |
| POST | `/api/v1/admin/moderation/events/{id}/review` | ADMIN | Reviewer verdict `{note?, override?}` (`CONFIRM`/`NONE`) |

SSE events: `delta` (`{"text"}`), then `done` (`{"reply"}`) or `error` (`{"message"}`);
content moderation adds `moderation` (`{"action","category","direction"}`) before the close.

Error body: `{ "status", "error", "message" }`.
Chat is `503` when LLM is not configured, `502` when the upstream LLM fails,
`422` with `"error": "content_blocked"` when moderation refuses the turn.

**Image input (vision).** A message may carry `images`: up to 10 entries, each a
`data:image/...` base64 URI or an `http(s)` image URL (≤ 25M characters each).
Text and images travel together as OpenAI-style multimodal `content` parts, so
the chosen model must be vision-capable. `content` may be blank when images
are present (recognition without a question); at least one of the two is
required. History entries come back as `{role, content, images?}` — the frontend
renders the images in the conversation.

Sessions are isolated per authenticated user (404 if not found or not yours).
Sessions and accounts are persisted to PostgreSQL by default and survive restarts; see [Persistence](#persistence).

### Persistence

By default (`agent.store=postgres`) users and conversations live in PostgreSQL:

| Table | Holds |
|---|---|
| `agent.users` | `username`, bcrypt `password_hash`, `roles text[]`, `email` (bound from the invite code) |
| `agent.sessions` | `id`, `owner` (FK to users), `created_at`, `messages jsonb` |
| `agent.session_images` | `session_id`, `image_id` (SHA-256 of content), `content` — externalised `data:` images |

- **Schema** is managed by Flyway (`web/src/main/resources/db/migration`), applied at startup in the `agent` schema. Never edit a shipped migration — add `V2__*.sql` instead.
- **Users** are seeded from `agent.security.users` on first start only (`insert … on conflict do nothing`). After that the database is the source of truth: a password or role changed by hand is never overwritten, and removing a user from config does not delete the account. Changing your own password is `POST /api/v1/auth/change-password` (see [Auth](#auth)); adding a user or resetting someone else's password is SQL for now — there is no admin API for that yet.
- **The whole conversation** (including any [compression summary](#memory-compression)) is stored as one ordered JSON array per session, so a restart resumes exactly where it left off.
- **`data:` images are externalised** to `agent.session_images` (content-addressed) and the jsonb carries `ref:<sessionId>/<imageId>` markers instead of pixels, so per-turn writes stay small. History returns the refs as `GET /api/v1/sessions/{id}/images/{imageId}` URLs (fetched with auth), and the LLM request materialises them back into data URIs for vision models. Listings never read the payload at all (`jsonb_array_length` gives the count). `V5__externalize_session_images.sql` backfills rows written before this split (idempotent — safe to re-run).
- **Credentials never live in source.** Put `AGENT_DB_PASSWORD` in `.env` (gitignored) or the environment. The URL must state its TLS intent (`sslmode=require`) because the password would otherwise cross the network in plaintext.
- **`agent.store=memory`** reverts to process-local storage: no database is contacted at all, and the app warns loudly at startup. Intended for local experiments and tests only.

The health endpoint reports database reachability without needing authentication:

```bash
curl -s http://127.0.0.1:8080/api/v1/health
# { "status": "UP", "llmConfigured": true, "dbUp": true }
```

Example:

```bash
TOKEN=$(curl -s http://127.0.0.1:8080/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"change-me"}' | jq -r .token)

SID=$(curl -s http://127.0.0.1:8080/api/v1/sessions \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"systemPrompt":"Be brief."}' | jq -r .id)

curl -s "http://127.0.0.1:8080/api/v1/sessions/$SID/messages" \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"content":"Hello"}'

curl -N "http://127.0.0.1:8080/api/v1/sessions/$SID/messages/stream" \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"content":"Tell me a short story"}'
```

## Deployment (frontend and backend split)

The web UI and the gateway deploy independently: the jar is a pure API service,
and the frontend is a static Vite build served by nginx. Both are same-origin,
so the frontend calls relative `/api/v1/...` URLs and needs no CORS. One
workstation-local script at the project root drives both (gitignored because it
carries the server address):

```powershell
.\deploy.ps1              # full release: backend first, then frontend
.\deploy.ps1 backend      # backend only: bootJar -> upload jar/.env/mcp.json -> restart -> health check
.\deploy.ps1 frontend     # frontend only: build -> upload dist (atomic swap, *.old kept for rollback)
```

- **Frontend** lives in the sibling `frontend/` repository; `npm run build`
  emits `frontend/dist`. Its deploy never restarts any service.
- **Backend** is the `agent/` jar. It no longer bundles the UI.

The edge nginx serves the bundle from a read-only web root and proxies `/api/`
and `/actuator/` to the gateway on `127.0.0.1:8080` — including WebSocket
upgrades for the ASR stream and buffering-off for SSE chat streaming.
Fingerprinted `/assets/` files are cached for a year (`immutable`); `index.html`
is `no-cache`, so a deploy shows up on the next load.

Local development is unchanged: `npm run dev` on :5173 (its dev proxy forwards
`/api` to `127.0.0.1:8080`) next to `./gradlew :web:bootRun`.

## Use as a library

### LLM client

The model client is `AgentScopeChatClient` in `llm-agentscope` (AgentScope's
OpenAI-compatible model underneath), used through the `ChatModelClient` interface
from `llm-core`. Build it with `ChatModelClientFactory`, which owns the shared HTTP
transport, and close the factory on shutdown:

```java
import dev.kualu.agentscope.ChatModelClientFactory;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.ImageSource;
import dev.kualu.llm.client.LlmConfig;

LlmConfig config = LlmConfig.fromEnvironment();   // or new LlmConfig(baseUrl, apiKey, model)
try (var clients = new ChatModelClientFactory(ImageSource.passThrough(), config.idleTimeout())) {
    ChatModelClient client = clients.create(config);

    // One round, full reply (no tools)
    AssistantTurn turn = client.complete(List.of(ChatMessage.user("Hello")), List.of());

    // One streamed round: deltas as they arrive, full turn returned
    client.completeStream(List.of(ChatMessage.user("Tell me a story")), List.of(), System.out::print);
}
```

For tool use and multi-turn memory, run the client under `ToolLoop`, which drives the
rounds and commits the turn to a `ConversationMemory`:

```java
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.tools.ToolLoop;

ConversationMemory memory = new ConversationMemory().addSystem("You are a terse assistant.");
ToolLoop loop = new ToolLoop(client, List.of(/* AgentTool instances */));
String reply = loop.run(memory, "My name is Ada.");
String followUp = loop.run(memory, "What is my name?");   // sees the earlier exchange
```

User turns may carry images (URLs or `data:` URIs) for vision models, as multimodal
`image_url` content parts: `ChatMessage.user("What is in this picture?", List.of("data:image/png;base64,..."))`.

To keep the payload bounded over a long session, wrap the memory with `MemoryCompressor` (see [Memory compression](#memory-compression)):

```java
import dev.kualu.llm.memory.MemoryCompressor;

MemoryCompressor compressor = new MemoryCompressor(client, 32000, 4096, null, 4000);
// before each turn:
compressor.maybeCompress(memory, "session=abc");
```

`ModelCatalog.list(http, baseUrl, apiKey)` returns the model IDs an OpenAI-compatible
upstream offers (`GET /models`).

Errors are thrown as `LlmException` (status code + response body available via `statusCode()` / `responseBody()`).

### HTTP client

```java
import dev.kualu.http.HttpClient;

HttpClient http = new HttpClient();
var response = http.post(
    "https://httpbin.org/post",
    Map.of("Content-Type", "application/json"),
    "{\"ok\":true}");
System.out.println(response.statusCode() + " " + response.body());
```

Streaming responses:

```java
var response = http.postLines(url, headers, body);
try (var lines = response.body()) {
    lines.forEach(System.out::println);
}
```

## JPMS

Module name: **`dev.kualu.agent`** (from `llm-core`)

```java
module your.app {
    requires dev.kualu.agent;
}
```

## Tests

```bash
./gradlew test
```

Covers HTTP client, LLM config, the `ChatModelClient` contract on the AgentScope client (`ChatModelClientContractTest`: multimodal image content, SSE, the function-calling protocol, usage, stalls, cancellation and error paths), the model listing, the tool-call loop, conversation memory, memory compression (layout, incremental summary, cut-point safety, failure handling), console commands, session store isolation, JWT login/security, and REST session/message APIs.

Persistence is covered by integration tests that run a real PostgreSQL via
[io.zonky.test:embedded-postgres](https://github.com/zonkyio/embedded-postgres) — no Docker required.
They apply the real Flyway migrations and verify owner isolation, restart-equivalent reads,
compressed-summary round-trips, and that a seeded account is never overwritten.
