-- Per invocation, independent of turn-level billing totals. Owner inherited from session.
create table agent.context_triage_events (
    invocation_id uuid primary key,
    session_id uuid not null references agent.sessions(id) on delete cascade,
    turn_id uuid not null,
    run_id text,
    round_number int not null,
    started_at timestamptz not null,
    agent_role text not null,
    model text,
    policy_version text not null,
    mode text not null,
    target int not null,
    decision text not null,
    reason text not null,
    estimated_before bigint,
    estimated_after bigint,
    omitted_groups int not null,
    excerpts int not null,
    selection_micros bigint not null,
    prompt_tokens int,
    cached_tokens int,
    completion_tokens int
);
create index context_triage_session_turn on agent.context_triage_events(session_id, turn_id);
create index context_triage_started on agent.context_triage_events(started_at);
