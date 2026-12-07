---
feature: memory-summarization
status: delivered
updated: 2026-12-07
source: main
---

# Conversation Memory Summarization

## Report

**What was built** — a `MemoryCompressor` in `llm-core` folds older turns into an incremental summary so the request payload stays bounded. Folding is non-destructive: `ConversationMemory.messages()` keeps every raw turn (what `/history`, the web history API and persistence see), the `【历史对话摘要】` summary marker sits at the fold point, and the new `ConversationMemory.context()` — `[system 原提示][摘要 system][最近原文]` — is the bounded view actually sent to the model (`withUser` and `ToolLoop` build payloads from it). The summary is identified by the `【历史对话摘要】` marker, and the verbatim tail always starts at a `user` turn (rolling back if needed) so no run is split and no tool result is orphaned. Both `web` (`ChatService`) and `cli` (`ChatConsole`) compress on the request path; compression failure never blocks the user-visible turn. Thresholds are token-driven and configurable (`agent.memory.*` / `AGENT_MEMORY_*`, default `max-tokens` 500000 / `keep-tokens` 4096, on by default) and validated at startup. Compression events are logged via slf4j (INFO on success, WARN on failure, DEBUG on skip); `llm-core` gained `slf4j-api`, `cli` gained `slf4j-simple`. `/history` and the web history API hide the summary marker. Since 2026-11-25 compression is a two-stage ladder: bulky tool results are digested first (in-place, `【工具结果摘要】`-marked) and the conversation fold only runs when that is not enough (see Journey log).

**Verification** — `./gradlew test` PASS across llm-core, cli, web. Independent read-only review found no blockers; its concerns were fixed (CLI `/history` over-filtering by content, web/cli divergent validation when disabled, null exception message, imprecise skip log) or documented as known limitations (a system prompt starting with the summary marker is indistinguishable from a summary). The 2026-11-05 revision (non-destructive folding, see Journey log) re-verified with `./gradlew test` PASS. The 2026-11-25 two-stage ladder re-verified with `./gradlew test` PASS (48 `MemoryCompressorTest` cases including the digest stage, plus a web end-to-end digest case).

## [S1] Problem

`ConversationMemory` 只追加不裁剪（`llm-core/.../ConversationMemory.java`），每轮通过 `withUser()` 把**完整历史**拼进请求发给 LLM。长对话的 payload 线性增长，最终撞模型上下文上限报错；同时每轮重复发送旧内容，成本无界。

需要在**保留可继续工作的上下文**的前提下，把较早的历史压成摘要，使 payload 大小有界。用户已选定摘要（而非简单截断 / 滑动窗口）作为压缩方式，触发条件用**消息条数**。

## [S2] Design

### [S2.1] 压缩策略：结构头 + 摘要 + 最近 N 条原文

压缩**不丢原文**：`ConversationMemory.messages()` 永远保留完整对话（`/history`、历史 API 与持久化都读它），被折叠的只是发给模型的上下文视图 `context()`。

存储布局（摘要标记停在折叠分界点，原文轮次分列两侧）：

```
[0]       system   原系统提示（若创建会话时提供）
[1..p]    user/assistant/tool   已折叠进摘要的原文轮次（留在历史中，不发给模型）
[p+1]     system   【历史对话摘要】<summary>     ← 折叠分界点
[p+2..k]  user/assistant/tool   最近的原文轮次（keep-tokens 预算内）
```

`context()` 视图（真正发给模型的 payload）：

```
[0]     system   原系统提示（若存在）
[1]     system   【历史对话摘要】<summary>
[2..]   user/assistant/tool   最近的原文轮次
```

**不变量**

1. 索引 0 恒为原 system 提示（若存在）；它永不参与压缩、永不改写。**例外**：若原 system 提示本身以 `SUMMARY_PREFIX` 开头，则与摘要无法区分，会被当作旧摘要折叠掉（见 Journey log，已知限制）。
2. 摘要消息恒为 `system` 角色，内容以固定前缀 `MemoryCompressor.SUMMARY_PREFIX = "【历史对话摘要】"` 开头，靠前缀识别（而非靠位置）；折叠分界点取**最后一条**摘要标记。至多保留一条摘要标记——增量压缩把旧标记的正文并入新摘要后移除旧标记。
3. 原文段（verbatim tail）**起点必须落在 `user` 消息上**。若按条数算出的切点不是 `user`，向更早方向回退到最近的 `user` 消息——宁可多留几条，也不切断一轮问答、不孤立 `tool` 结果。回退带来的余量通常 ≤ 3 条。
4. 若非结构部分找不到 `user` 切点（例如全部是 tool/assistant 残片），跳过本轮压缩。
5. **原文轮次永不删除**：折叠只移动摘要标记；`messages()` 里的 user/assistant/tool 轮次自进入历史起一直保留，`/history` 与持久化因此永远完整。

**触发与结果**

- 触发：context 的 **token 占用** `> maxTokens`（评估时机见 S2.6）。占用优先取最近一条 assistant 消息实测的 `usage.promptTokens`（该次请求真实携带的全量上下文，含请求期开销）；无实测值（旧会话、不上报 usage 的供应商）退回对 context 文本的估算（宽字符 ≈1 token/字，其余 ≈4 字符/token，图片按 850 token/张）。按 context 而非 `memory.size()`——历史只增不减，用 `size()` 会在长会话里每轮误触发。
- 压缩后 `context()` 的 token 占用 ≈ `keepTokens` + 摘要（± S2.1-3 的回退余量），涨回 `maxTokens` 再压下一轮；`messages()` 只增不减。
- 边界合法前提：`keepTokens >= 1` 且 `maxTokens > keepTokens`，配置期校验失败则拒绝启动（见 S2.5）。

**增量摘要**

第二次及以后的压缩不重放全部历史：

- **旧摘要**（去掉前缀后的正文）作为 `previousSummary` 传入；
- **新变旧的原文轮次**（上次 tail 中被挤出去的部分）作为 `turns` 传入；
- 二者一起合成新摘要，落在新的折叠分界点；旧摘要标记被移除，更早已折叠的原文继续留在 `messages()`、继续只由摘要代表。

这样单次压缩的 LLM 输入有界（`FOLD_INPUT_CHARS` 封顶，见 S2.4），不随会话总长度增长。

### [S2.2] `MemoryCompressor`（`llm-core`，包 `dev.kualu.llm.memory`）

```java
package dev.kualu.llm.memory;

/** Compresses conversation history into an incremental summary. */
public final class MemoryCompressor {

    /** @param maxMessages  触发阈值（context 条数，含 system / 摘要）
     *  @param keepMessages 压缩后保留的原文条数
     *  @param instruction  摘要指令（null → 用默认指令） */
    public MemoryCompressor(LlmClient llm, int maxMessages, int keepMessages, String instruction)

    /**
     * 若 {@code memory.context().size() > maxMessages} 则压缩：原文保留在
     * {@code messages()}，摘要标记移到折叠分界点。
     * 摘要 LLM 调用失败时不动历史、只记 WARN——压缩是优化，不属于用户可见的那一轮。
     *
     * @param context 日志关联标识（web 传 {@code "session=" + id}，cli 传 {@code "cli"}），可为 null
     * @return true 表示发生了压缩
     */
    public boolean maybeCompress(ConversationMemory memory, String context)

    static String summarizePrompt(String previousSummary, List<ChatMessage> turns) // 测试可见
}
```

- 依赖 `LlmClient.chat(List<ChatMessage>)` 做一次非流式摘要调用；不新增抽象接口（当前只有一个实现、一处调用）。
- 测试用可控 `LlmClient` 子类注入固定摘要文本，不打真实网络。
- 不在 `ConversationMemory` 内部做压缩——它是无行为容器，保持 dumb；带 LLM 依赖的策略放这里。
- 线程安全：本类无可变状态；并发由调用方的 per-session 锁（web）或单线程（cli）保证，与现状一致。
- 日志走 slf4j（事件与级别见 S2.8）；`context` 只用于日志前缀，不参与压缩逻辑。

### [S2.3] `ConversationMemory` 变更

```java
/** 整体替换历史（防御性拷贝）。供压缩器、tool loop commit、会话恢复使用。 */
public ConversationMemory replaceAll(List<ChatMessage> newHistory)

/** 有界的请求视图：[system 原提示][摘要][折叠分界点之后的原文]。 */
public List<ChatMessage> context()
```

- `replaceAll`：`null` 元素 / `null` 入参 → NPE；空列表合法（等价于 `clear()` 后无内容）。
- `messages()` 返回完整历史（含已折叠原文），供 `/history`、历史 API 与持久化读取；`context()` 只返回发给模型的有界视图；`withUser()` 基于 `context()` 拼请求。
- 压缩器据此识别 system / 摘要 / tail（摘要按前缀识别，折叠分界点取最后一条摘要标记）。
- 不引入 `removeRange` / `subList` 之类的细粒度 API——压缩只移动摘要标记，整表替换最简单。

### [S2.4] 摘要 Prompt

摘要调用的 `messages` 为单条 `system` 指令 + 一条 `user` 载荷。

**默认指令不写死在代码里**，而是作为 classpath 资源与实现解耦：

| 项 | 位置 |
|---|---|
| 默认指令正文 | `llm-core/src/main/resources/dev/kualu/llm/summarize-instruction.txt` |
| 加载 | `MemoryCompressor.loadDefaultInstruction()`，UTF-8 读入后 `strip()` |
| 覆盖 | 构造参数 `instruction` / `agent.memory.instruction` / `AGENT_MEMORY_INSTRUCTION` |
| 缺失 | 视为打包错误，类初始化直接抛 `IllegalStateException`（不做静默回退） |

调提示词（摘要要保什么、什么语气、输出什么）只改 `.txt`，不动 Java 代码、不用重新编译逻辑。指令正文覆盖：用户目标与约束、关键决策及理由、具体事实（名称/路径/ID/命令/版本/报错原文）、已完成与未决事项；用与对话相同的语言，密度优先，只输出摘要本体。指令同时强制两条输出纪律：把 `[Older turns]` 当只读历史（不得续写、不得回答其中消息、不得对用户说话），并要求输出以 `# 摘要` 一级标题开头（英文会话用 `# Summary`）——把摘要与"聊天回复"锚定区分开。

`user` 载荷格式（**仍在代码里**——它是请求装配结构而非提示词措辞，`summarizePrompt` 一处组装）：

```text
[Previous summary]
（首次压缩时为 "(none)"，否则为去掉前缀的旧摘要正文）

[Older turns]
role: content
role: content
...
```

**输入有界（2026-11-20 修订）**：`[Older turns]` 里每条 `content` 都被 `abbreviate()` 截断——普通 user/assistant 轮次上限 `MAX_TURN_CHARS = 2000`，`tool` 结果上限 `MAX_TOOL_CHARS = 240`，超出部分带 `… [truncated N chars]` 标记。tool 结果是搜索原文 dump、不是对话，所以缩得最狠，避免它把真正的问答淹没（此前正是无界 tool dump 撑爆摘要模型输入、导致"只总结第一个问题"）。截断做了代理对（surrogate pair）安全处理。

**输入与截断再收界（2026-12-07 修订）**：① assistant 轮 `toolCalls` 的 `arguments` 同样经 `abbreviate()` 截断（`MAX_TOOL_ARGS_CHARS = 400`）——arguments 可携带整个文件体，是无界输入的另一条漏网路径。② fold 请求整体按渲染后 `FOLD_INPUT_CHARS = 64000` 封顶：`prepare` 只折最旧切片中装得下的轮次，剩余原文留待后续折叠；切点沿用 user 边界规则——预算落在 run 中间先回退到 run 起点，回退到 0 则前滚到下一个 user 整段折叠，**宁可单 run 略超预算也不拆 run**。③ 摘要正文超 `max-summary-chars` 的机械截断改为 `truncateSummary`：保留首行 `# 标题` 与结尾段、中段打 `… [truncated]` 标记（旧的保头砍尾会正好砍掉最新问题与未决事项）；指令（`summarize-instruction.txt`）同步改为「预算不足时先淘汰最旧的清单项，最新问题/目标/未决永不淘汰」，并告知截断保尾、关键内容收尾放置。

返回文本写回时加上前缀：`【历史对话摘要】` + 返回文本。增量压缩前，旧摘要正文会先经 `stripSummaryHeading()` 剥掉开头的 `# 摘要`/`# Summary` 标题行，避免二次折叠叠加出 `# 摘要\n# 摘要`。

**后端兼容性**：摘要以独立 `system` 消息出现在折叠分界点（OpenAI 风格普遍支持）。若目标后端只允许单条 system，改为把摘要拼进原 system 提示末尾——改动集中在 `buildSummaryMessage` 一处。

### [S2.5] 配置

| Web key | CLI env | 默认 | 说明 |
|---|---|---|---|
| `agent.memory.enabled` | `AGENT_MEMORY_ENABLED` | `true` | 总开关，关掉即回退到全量历史 |
| `agent.memory.max-tokens` | `AGENT_MEMORY_MAX_TOKENS` | `32000` | 触发阈值（context 的 token 占用；优先取最近一次模型调用实测的 `usage.promptTokens`，无实测值按文本估算） |
| `agent.memory.keep-tokens` | `AGENT_MEMORY_KEEP_TOKENS` | `4096` | 压缩后保留原文的 token 预算（按 user 轮边界回退，可略超） |
| `agent.memory.instruction` | `AGENT_MEMORY_INSTRUCTION` | 见 S2.4 | 自定义摘要指令 |

校验（启动期失败，不做静默回退）：

- `keepTokens >= 1`
- `maxTokens > keepTokens`
- 非正整数 → 拒绝启动

`enabled=false` 时不注册压缩器（web）/ 不调用（cli），行为与现状逐字节一致，**且不做上述校验**——禁用的特性不应因未被使用的参数拦住启动（web 与 cli 一致）。

### [S2.6] 集成

**时机：web 在当轮结束之后异步压缩，cli 在构建 payload 之前同步压缩。** web 让压缩彻底离开用户可见的那一轮（跨阈值的当轮仍发一次未压缩 payload，下一轮才看到折叠后的 context）；cli 保持同步、失败即跳过。

`web` — `ChatService.chat` / `chatStream` 在 tool loop 结束后调用 `scheduleCompress(session)`：`shouldCompress` 命中就把 `runCompression` 提交到单线程 daemon `compressExecutor`。`runCompression` 分三步——会话锁内 `prepare` 取折叠计划 → 锁外 `summarize`（慢模型不阻塞下一轮）→ 再锁内 `apply` 并持久化（折叠点移动后用 `replaceMessages` 全量重写）。失败只记 WARN，历史不动，下一轮重试。

- 压缩器通过 Spring `@ConfigurationProperties(prefix = "agent.memory")` 注入，未启用时不占 bean。
- `prepare`/`apply` 在 per-session 锁内，`summarize` 在锁外；单线程 executor 保证同一会话的折叠串行，与既有"同一会话串行"语义一致。
- `ChatService.history()` 现在只筛 `user`/`assistant`，摘要的 `system` 消息天然不进历史 API——保持不变，本特性不改 HTTP 契约。
- 启动期由 `ChatService`（或配置 bean）打一条 `INFO`：`memory-compress configured: ...`（见 S2.8）。

`cli` — `ChatConsole`（`cli/.../ChatConsole.java`）在 `memory.withUser(message)` 之前同步调用 `compressor.maybeCompress(memory, "cli")`（prepare + summarize + apply 一体）。压缩器由 `Main` 按 env 构造后传入；`ChatConsole` 现有构造器保持兼容（新增一个重载或接受 nullable 压缩器，null = 关闭）。

- `/history`、`/status` 的行为不变；`/status` 的 `memory size` 仍是 `memory.size()`（完整历史条数，压缩不减小它——历史要完整保留）。
- `/clear` 仍然 `memory.clear()`，摘要随历史一起丢弃。

### [S2.7] 失败语义

| 情况 | 行为 |
|---|---|
| 未到阈值 | 直接返回 false，不发任何请求 |
| 摘要 LLM 调用抛 `LlmException` / 其它异常 | **不改历史**、不向上抛；记 `WARN`（见 S2.8），本轮按当前 context 照常发请求；下一轮重试 |
| 配置非法 | 启动期失败（web）/ 构造期抛 `IllegalArgumentException`（cli） |
| 找不到合法 `user` 切点 | 跳过压缩，返回 false |
| 压缩后恰好触发 HTTP 4xx（如 payload 超限） | 与现状一致：映射为上游错误，不因本特性改变错误面 |

核心原则：**压缩永不阻断用户可见的那一轮回复**。它是 payload 的优化路径，不是正确性路径。

### [S2.8] 日志

本仓库目前**没有任何日志调用**（`cli` 只用 `System.out/err`，`web` 也没打过一条）。本特性引入首个日志点，门面用 **slf4j-api**：

- `llm-core/build.gradle.kts` 增加 `implementation("org.slf4j:slf4j-api")`；`module-info.java` 加 `requires org.slf4j;`（现仅有 `java.net.http` / `com.google.gson`）。
- `web` 零改动——Spring Boot 自带 logback 绑定。
- `cli` 增加 `runtimeOnly("org.slf4j:slf4j-simple")`，输出走 stderr，不污染 stdout 的对话内容。

**事件与级别**（logger 名统一 `dev.kualu.llm.memory.MemoryCompressor`）：

| 事件 | 级别 | 示例 |
|---|---|---|
| 压缩成功 | `INFO` | `memory-compress[session=abc123]: context 24 -> 6 (folded 14 turns, summary 812 chars, input 5230 chars)` |
| 摘要失败 | `WARN` + throwable 栈 | `memory-compress[session=abc123] FAILED: <reason>; history left unchanged (size 24)` |
| 无合法切点跳过 | `DEBUG` | `memory-compress[session=abc123] skipped: no user-turn cut point (size 24)` |
| 配置加载（启动期，由调用方打） | `INFO` | `memory-compress configured: enabled=true, max-tokens=500000, keep-tokens=4096` |

**不记录**：未到阈值的调用。那占绝大多数轮次，打了就是噪音；需要排查时开 `DEBUG` 看 skip 事件即可。

**上下文关联**：`maybeCompress(memory, context)` 的 `context` 直接进日志方括号前缀——web 传 `session=<id>`（`ChatService` 已持有 `Session`），cli 传 `cli`；传 `null` 时方括号整体省略，前缀退化为 `memory-compress:`。

**INFO 行的指标口径**（便于 grep，也为后续接监控留好字段名）：

| 字段 | 含义 |
|---|---|
| `context N -> M` | 压缩前后发给模型的 context 条数 |
| `folded K turns` | 本次被并入摘要的原文条数 |
| `summary S chars` | 新摘要正文长度（不含 `【历史对话摘要】` 前缀） |
| `input N chars` | 摘要请求正文字符数（含指令与 user 载荷），用于诊断超长折叠 |
| `elapsed T ms` | 摘要 LLM 调用耗时（cli 同步路径在 `maybeCompress` 里单独打 `summarisation call N ms`） |

日志文案不作为对外契约。`llm-core` 单测只断言行为与返回值，不断言日志文本（默认 NOP 绑定）；`web` 侧可选用 logback `ListAppender` 断言失败路径确实发了 WARN，不阻塞主线交付。

### [S2.9] Tests

`llm-core` — `MemoryCompressorTest`：

- 低于阈值：历史不变，摘要 LLM **零调用**。
- 高于阈值：旧轮次被并入摘要但**原文保留在 `messages()`**；`context()` 呈 `[system 原提示][摘要][tail]`；原 system 提示逐字节不变。
- tail 起点必为 `user`：构造切点落在 `assistant`/`tool` 的输入，断言回退到更早的 `user`。
- 增量：连续两次压缩，断言第二次的调用入参含旧摘要正文 + 被挤出的轮次，且不含更早原文。
- 增量标题不叠加：旧摘要以 `# 摘要` 开头时，二次压缩的 `[Previous summary]` 已剥掉标题、不含旧标题。
- 输入截断：长 user/assistant 轮次被截到 `MAX_TURN_CHARS`、长 tool 结果被截到 `MAX_TOOL_CHARS`，带 `[truncated]` 标记且原文不整段外发。
- 摘要失败（stub 抛异常）：历史与调用前完全一致，返回 false，不抛。
- 前缀识别：已有摘要能被找到并正确剥离前缀；不含前缀的 system 消息不会被误认。
- 配置校验：`keepTokens < 1`、`maxTokens <= keepTokens`、非正数 → `IllegalArgumentException`。

`llm-core` — `ConversationMemoryTest` 补 `replaceAll` 语义（替换、防御性拷贝、空列表）与 `context()` 视图（无摘要 = 全量、跳过折叠轮次、`withUser` 基于 context）。

`web` — `ChatServiceTest` 补：压缩在构建 payload 之前被调用；压缩失败不影响返回 reply 与历史写入；压缩后 `messages()` / `history()` 仍含全部轮次。

`cli` — 补长会话触发压缩（stub LlmClient），`/history` 输出不含摘要 system 消息。

日志覆盖（见 S2.8）：`llm-core` 不断言日志文本；`web` 可选用 logback `ListAppender` 断言「失败路径发 WARN 且历史不变」「成功路径发 INFO 含 size 前后值」。未到阈值零日志靠 code review 保证，不为此引入测试绑定。

## [S3] Out of Scope

- 按 token 触发（需要 tokenizer 或字符系数估算）；本版只按消息条数。
- 异步 / 后台压缩；本版同步压在请求路径上。
- 持久化 `SessionStore`（Redis/DB）；压缩后的内存形态随会话丢弃。
- 跨会话记忆、向量检索、RAG。
- 单条消息内裁剪（如超长 tool 输出截断）。
- 摘要质量评估 / 多候选摘要。
- 对 HTTP API 契约的任何变更（摘要不进 `/messages`）。

## Tasks

- [x] T1: `ConversationMemory.replaceAll` — acceptance: 单测覆盖替换、防御性拷贝、空列表 (covers: S2.3)
- [x] T2: `MemoryCompressor` 布局规则（结构头 / 摘要 / tail、`user` 切点回退、前缀识别）— acceptance: S2.9 对应单测全绿，不依赖真实 LLM (covers: S2.1, S2.2)
- [x] T3: 增量摘要 prompt 与 `LlmClient` 调用 — acceptance: 二次压缩入参含旧摘要 + 新变旧轮次；prompt 与 S2.4 一致 (covers: S2.4)
- [x] T4: slf4j 接线与压缩日志（`llm-core` 依赖 + `module-info` + `cli` 绑定 + 事件级别）— acceptance: 成功 INFO、失败 WARN（带栈）、跳过 DEBUG；`context` 进日志前缀；未到阈值零日志 (covers: S2.8)
- [x] T5: 配置校验 + web 接入（`agent.memory.*`，`ChatService` 压缩先于 `withUser`）— acceptance: `ChatServiceTest` 覆盖压缩前置与失败不阻断；非法配置启动失败；启动期打出配置 INFO (covers: S2.5, S2.6, S2.7)
- [x] T6: cli 接入（env 配置 + `ChatConsole` 重载）— acceptance: 长会话触发压缩；`/history` 不含摘要；现有命令行为不变 (covers: S2.6)
- [x] T7: README 更新（配置表、压缩行为、日志级别说明）— acceptance: 文档与真实配置键、默认值一致 (depends: T5, T6)
- [x] T8: `./gradlew test` 三模块全绿 + 独立复审 — acceptance: 无回归，S2.9 全覆盖 (depends: T1–T7)

## Journey log

- **提示词拆出到资源文件**：`DEFAULT_INSTRUCTION` 原本是 `MemoryCompressor` 里的 text block，改提示词要重编 Java。改为 `llm-core/src/main/resources/dev/kualu/llm/summarize-instruction.txt`，类初始化时读入。边界划在「措辞 vs 结构」：指令正文（要保什么、什么语气）进文件；`summarizePrompt` 的 `[Previous summary]` / `[Older turns]` 框架留在代码——那是请求装配结构，且中间要插入动态内容，做成模板反而多一层替换机制。若日后要连框架一起外置，再引入模板占位符即可。资源缺失当作打包错误抛 `IllegalStateException`，不做静默回退（静默空指令会静默毁掉摘要质量）。
- **`/history` 与摘要的张力**：S2.6 写"`/history` 行为不变"，S2.9 又要求"`/history` 输出不含摘要 system 消息"。两者不完全一致。落地时按 S2.9 执行——`printHistory` 过滤掉 **`role == system` 且** 内容以 `SUMMARY_PREFIX` 开头的消息，原 system 提示照常显示，命令的形状（列表、序号、preview）不变。只按内容前缀过滤会误伤恰好以该前缀开头的 user/assistant 轮次，所以必须同时限定 `system` 角色。这与 web 侧 `ChatService.history()` 天然滤掉 system 的行为对齐。
- **不变量 1 与 2 的冲突（已知限制）**：原 system 提示若**以** `SUMMARY_PREFIX` 开头，与摘要无法区分，会被当作旧摘要折叠。试过用 `ChatMessage.toolCallId` 做唯一标记来根治，但 `LlmClient` 会把非空 `tool_call_id` 原样写进请求体，system 消息带上它属于非标准字段，可能被后端拒收——为一个需要用户刻意命名才会撞上的边界污染所有请求体，不划算。结论：保留前缀识别，用测试钉住当前行为，把这条例外写进 S2.1 不变量 1。前缀出现在**中间**则安全，已有测试覆盖。
- **摘要返回空文本要当失败**：spec 没写这条。但 LLM 返回空白摘要会把被丢弃的轮次整体静默吞掉，属于外部 API 边界的正确性问题，所以按 S2.7 的失败路径处理（`WARN` + 历史不动）。
- **`LlmClient` 可继承**：测试直接 `extends LlmClient` 覆写 `chat`/`chatStream` 打桩，没有为可测性引入额外的 `Summarizer` 接口——保持 spec 里"不新增抽象"的决定。
- **`llm-core` 的 slf4j 是 `implementation` 不是 `api`**：`module-info` 里是 `requires org.slf4j`（非 `requires transitive`），下游编译期看不到 slf4j 类型。所以 `cli` 需要显式再声明一次 `slf4j-api` 才能在 `Main` 打启动日志。若日后想让库消费者直接编译依赖 slf4j，改成 `api` + `requires transitive` 即可。
- **切点回退会留多于 `keepMessages` 的原文**：回退幅度取决于 turn 边界，通常 ≤ 3 条。这是 spec S2.1-3「宁可多留」的刻意取舍，换来的是 tool 结果永不悬空。副作用是压缩后规模可能短暂超过 `maxMessages`，下一轮会自行纠正——spec 里的「≈」是认真的，不是硬上界。
- **压缩发生在 per-session 锁内**：web 侧 `maybeCompress` 在 `synchronized (session.memory())` 里，摘要 LLM 调用会拉长锁持有时间。与既有「同一会话串行」语义一致，但高峰并发下值得留意。
- **`turns.size() <= keepMessages` 的前置守卫被去掉了**：配置校验已保证 `maxMessages > keepMessages + 2`，而触发条件是 `size() > maxMessages`、头部最多占 2 条，所以 `turns.size() > keepMessages` 恒成立。改为让 `tailStartInTurns <= 0` 统一兜底，少一条不可达分支，也不会走到 `subList` 负数下标。
- **压缩改为非破坏性折叠（2026-11-05 修订）**：初版压缩用 `replaceAll` 原地丢弃旧轮次，但 `/history`、web 历史 API 与 `messages` jsonb 持久化都读 `messages()`——旧记录跟着消失，不符合「历史完整保留、只有发给 LLM 的是压缩上下文」的预期。修订后原文轮次永不删除：`messages()` 是完整历史，摘要标记停在折叠分界点（`[system][已折叠原文][摘要][tail]`），新增 `context()` 产出 `[system][摘要][tail]` 供 `withUser` / `ToolLoop` 拼请求。触发条件同步改为按 `context().size()` 计数（`messages()` 只增不减，按 `size()` 会在长会话每轮误触发）；增量摘要只喂「旧摘要 + 新变旧的轮次」，已折叠原文不再重放。持久化格式不变（摘要仍是 messages 数组里的 system 消息），旧压缩会话 `[system][摘要][tail]` 按「折叠点 = 摘要位置」解读即可兼容。代价是存储随会话线性增长——这正是「保留聊天历史」的题中之义，由会话生命周期兜底。
- **摘要输入有界 + 标题纪律（2026-11-20 修订）**：线上出现「历史对话摘要只总结第一个问题」——根因是摘要请求的**输入无上限**：`summarizePrompt` 把每条被折叠轮次的 `content()` 原样拼进 `[Older turns]`，`tool` 结果（web_search 单条最长 8000 字符）把真正的问答淹没，flash 摘要模型的注意力只落在开头第一条，且输出成聊天口吻而非摘要。修订分两层：① 指令（`summarize-instruction.txt`）加「`[Older turns]` 只读、不得续写/回答」+「输出以 `# 摘要` 标题开头」两条纪律；② 代码（`MemoryCompressor`）给输入加界——`abbreviate()` 按角色截断（`MAX_TURN_CHARS=2000`、`MAX_TOOL_CHARS=240`，带 `[truncated]` 标记），增量压缩前用 `stripSummaryHeading()` 剥掉旧标题避免叠加，成功日志加 `input N chars` 便于诊断超长折叠。部署侧摘要模型从 flash 换到 `mimo-v2.6-pro`（`AGENT_MEMORY_SUMMARY_MODEL`）。
- **触发与保留窗口改为 token 占用驱动（2026-11-24 修订）**：消息条数是坏的压力表——工具会话一条结果上万 token，20 条就爆窗；闲聊 50 条短消息才几千 token，却按条数误触发。前置工作先在每轮 assistant 消息上持久化了上游实测的 `usage`（`session_messages.token_usage`），本次把压缩触发与折叠几何都换成 token：① 触发阈值 `maxTokens`（默认 500000）——占用取最近一条 assistant 消息实测的 `usage.promptTokens`（该次调用真实携带的上下文），无实测值退回 `estimateTokens` 文本估算（宽字符 1 token/字、其余 4 字符/token、图片 850 token/张，仅作压力表，不是分词器）；② 保留窗口改 `keepTokens` 预算（默认 4096）——从尾部往回收到预算为止（最新一条独超预算也保留），再按 user 轮边界回退。**保留窗口必须一起改成 token**：若触发按 token、窗口按条数，折叠后 tail 仍超阈值且「无可折叠内容」（`tailStartInTurns <= 0`），压缩器陷入空转。配置项 `AGENT_MEMORY_MAX_MESSAGES`/`AGENT_MEMORY_KEEP_MESSAGES` 随之替换为 `AGENT_MEMORY_MAX_TOKENS`/`AGENT_MEMORY_KEEP_TOKENS`，校验改为 `keepTokens >= 1` 且 `maxTokens > keepTokens`。成功日志改为 `context N msgs/~X tok -> M msgs/~Y tok`。
- **两级压缩阶梯：先工具调用摘要、再对话折叠（2026-11-25 修订）**：阈值一到就把整段对话折进摘要是过重的第一档——token 压力的大头是 tool dump（web_search 单条近 8000 字符），而对话轮次才是最不该丢的。改为阶梯：① **阶段一（工具调用摘要）**——context 内每条超过 `DIGEST_FLOOR_CHARS=600` 的 `tool` 结果经一次 LLM 摘要（按 `toolCallId` 输出 JSON 数组、每条摘要上限 `MAX_DIGEST_CHARS=400`），**原地替换 content、保留 `toolCallId`**（请求里的 tool_call 配对仍然成立）；对话轮次原样不动。② 若此时估算占用已 ≤ `maxTokens`，**就此停止**；③ **阶段二（对话折叠）**——原折叠逻辑只在工具摘要不够时才跑。关键取舍：(a) 用户选定 LLM 摘要而非机械截断（保路径/数字/报错等精确值），范围为 context 内**全部**工具结果（含 keep 窗口内的）；(b) 600 字符门槛——短结果缩不动、加上前缀反而变大，阈值下不值得打 LLM，也使既有小工具用例行为逐字节不变；(c) **这是「原文轮次永不删除」不变量的唯一例外**：tool 结果是数据 dump 不是对话，`/history` 与历史 API 本就不展示 tool 行，原文被摘要替换可接受；user/assistant 永不动；(d) 摘要输入同样有界——每条原始结果截到 `MAX_DIGEST_INPUT_CHARS=8000`、按 `DIGEST_BATCH_COUNT=24` 条/`DIGEST_BATCH_CHARS=64k` 字符分批打多次调用，不重蹈 2026-11-20 无界输入的覆辙；(e) 输出用 JSON 数组按 `toolCallId` 映射（Gson 解析，容忍围栏/前后废话），漏掉的 id 保持原文、不可解析整体放弃——宁可不压也不误伤。阶段一原地改写后，实测 `usage.promptTokens` 描述的是**上一次**请求、立刻过期，拿它判断「是否降到阈值下」永远为否、阶梯形同虚设——门槛判断改用 `stillOverThreshold()`（`estimateContextTokens` 文本估算），误差由下一轮实测自愈。折叠 prompt 里已摘要的 tool 结果**整条放行**（≤408 字符、有界且密，正是摘要者该读的），原始 dump 仍截 240。失败语义延续「压缩永不阻断」：摘要调用失败/返回不可解析 → tool 原文不动、直接落进阶段二（退化为旧行为）。web 侧两级各自 prepare（锁内）→ summarize（锁外）→ apply + `replaceMessages` 全量持久化（digest 是原地改写内容，append-only 表达不了）。新指令文件 `tool-digest-instruction.txt`（JSON 输出纪律 + 精确值逐字保留），与 `summarize-instruction.txt` 同样可独立调优。
- **fold 请求与摘要截断再收界（2026-12-07 修订）**：独立复审发现四个问题，一次修掉。① **fold 请求总量无界**——11-20 只封了单轮（2000/240 字符），`[Older turns]` 的轮数不设限，单次折叠输入约 `maxTokens - keepTokens` 个 token 的轮次、随 `maxTokens` 线性放大；digest 阶段有 24 条/64k 分批，fold 没有对等物。改为 `FOLD_INPUT_CHARS=64000`（渲染后字符）封顶：只折最旧切片、剩余留待后续（每轮压缩折一段，尾部自然收敛，触发阈值不降就不缺折叠机会）；run 不拆——预算落 run 中间先回退、回退到 0 则前滚整段折，单 run 略超有界可接受。② **`toolCalls.arguments()` 无界进摘要输入**——`summarizePrompt` 对 `content` 有界、对 arguments 原样拼入，写文件/Office 类工具的 arguments 可带全文，一条即撑爆请求（11-20 同类问题漏网；`messageTokens` 早把 arguments 计入触发估算，输入侧漏了）。补 `MAX_TOOL_ARGS_CHARS=400`。③ **摘要机械截断方向反了**——`truncate` 保头砍尾，而摘要是「时间序问题清单在前、未决收尾」，超预算被砍的恰是最新的诉求；且指令同时要求「每问不丢」（线性增长）与「守住预算」，长会话必撞车。改为 `truncateSummary`（保首行标题 + 结尾段、中段打 `… [truncated]` 标记），指令改为「预算不足先淘汰最旧清单项，最新问题/目标/未决永不淘汰」并告知截断保尾。④ **压缩成功日志丢 session 归因**——异步拆分后 `apply`/`applyToolDigest` 硬编码 `logPrefix(null)`，web 多用户下 INFO 行无法归属会话（偏离 S2.8 口径）。`prepare`/`apply`/`applyToolDigest` 显式增加 `context` 参数（与 `maybeCompress` 同约定），web 传 `session=<id>`。顺带修正 S2.5 表 `max-tokens` 默认值漂移（500000→32000，2164092 起生效）。窄测试：`MemoryCompressorTest` 53 绿（新增 fold 预算/整 run 前滚/args 截断/截断保尾 5 例）、`ChatServiceTest` 13 绿。
