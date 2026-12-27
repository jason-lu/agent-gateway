-- "Always allow" answers to tool permission prompts (spec react-agent-turn-loop S2.5).
-- scope tells a user's own server ('own') from a shared one ('shared') with the same name.
create table agent.user_tool_grants (
    owner      text        not null references agent.users (username),
    scope      text        not null check (scope in ('own', 'shared')),
    server     text        not null,
    tool       text        not null,
    created_at timestamptz not null default now(),
    primary key (owner, scope, server, tool)
);
