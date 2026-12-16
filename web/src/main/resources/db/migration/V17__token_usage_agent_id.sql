-- Sub-agent attribution for token usage (spec agentscope-migration S2.11, P4.3).
-- null = the user-facing chat (orchestrator) or a memory-compression run;
-- otherwise the configured sub-agent id (e.g. 'coder'). A delegating turn writes
-- one orchestrator row plus one row per sub-agent, so sums over all rows still
-- equal what users consumed. Additive and nullable: no backfill, no down-migration.

alter table agent.token_usage_events add column agent_id text;
