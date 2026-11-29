-- Per-call token consumption for usage statistics (user + admin views).
-- One row per chat turn (tool-loop rounds summed) or memory-compression run.
-- Kept separate from session_messages: compression's replaceMessages rewrites
-- message created_at, which would misattribute history in aggregates.

create table agent.token_usage_events (
    id                bigserial primary key,
    created_at        timestamptz not null default now(),
    owner             text        not null,
    session_id        uuid,
    prompt_tokens     bigint      not null default 0,
    completion_tokens bigint      not null default 0,
    total_tokens      bigint      not null default 0,
    reasoning_tokens  bigint      not null default 0,
    cached_tokens     bigint      not null default 0
);

create index agent_token_usage_events_owner_created_idx
    on agent.token_usage_events (owner, created_at desc);

-- Backfill from per-message usage recorded so far (V15): one event per
-- assistant message round, best-effort history — message timestamps may
-- already reflect a later memory-compression rewrite.
insert into agent.token_usage_events
    (created_at, owner, session_id, prompt_tokens, completion_tokens,
     total_tokens, reasoning_tokens, cached_tokens)
select m.created_at, s.owner, s.id,
       coalesce((m.token_usage->>'promptTokens')::bigint, 0),
       coalesce((m.token_usage->>'completionTokens')::bigint, 0),
       coalesce((m.token_usage->>'totalTokens')::bigint, 0),
       coalesce((m.token_usage->>'reasoningTokens')::bigint, 0),
       coalesce((m.token_usage->>'cachedTokens')::bigint, 0)
from agent.session_messages m
join agent.sessions s on s.id = m.session_id
where m.token_usage is not null
  and coalesce((m.token_usage->>'totalTokens')::bigint, 0) > 0;
