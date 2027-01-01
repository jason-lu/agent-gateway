-- Run read-only with psql -X -v ON_ERROR_STOP=1 -f ops/triage-calibration.sql
-- A whole turn stays in one partition. Never adjust live budgets from this report.
with eligible as (
  select *, min(started_at) over (partition by turn_id) as turn_start
  from agent.context_triage_events
  where mode = 'shadow' and model is not null and started_at >= now() - interval '30 days'
), ranked as (
  select *, dense_rank() over (partition by policy_version, model, agent_role order by turn_start, turn_id) as seq
  from eligible
), samples as (
  select *, max(seq) over (partition by policy_version, model, agent_role) as turns,
         decision in ('SELECTED','UNCHANGED') and estimated_before > 0 and prompt_tokens > 0 as valid
  from ranked
), split as (
  select *, seq <= greatest(1, floor(turns * 0.7)) as training from samples
), fit as (
  select policy_version, model, agent_role, count(*) as observed,
         count(*) filter (where valid) as usable,
         count(distinct turn_id) filter (where training and valid) as train_turns,
         count(distinct turn_id) filter (where not training and valid) as test_turns,
         sum(prompt_tokens) filter (where training and valid)::numeric /
             nullif(sum(estimated_before) filter (where training and valid),0) as factor,
         min(estimated_before) filter (where training and valid) as low,
         max(estimated_before) filter (where training and valid) as high
  from split group by 1,2,3
), scored as (
  select f.*, s.prompt_tokens, s.estimated_before as raw,
         case when f.train_turns >= 3 and s.estimated_before between f.low and f.high
              then round(s.estimated_before * f.factor) else s.estimated_before end as adjusted,
         s.estimated_before between f.low and f.high and f.train_turns >= 3 as in_range
  from fit f left join split s on s.policy_version=f.policy_version and s.model=f.model
     and s.agent_role=f.agent_role and s.valid and not s.training
)
select policy_version, model, agent_role, observed, usable, train_turns, test_turns,
       case when train_turns >= 3 and test_turns > 0 then round(factor,4) end as candidate_factor,
       count(raw) as test_calls, count(*) filter (where in_range) as adjusted_calls,
       round(100*avg(abs(raw-prompt_tokens)::numeric/prompt_tokens),2) as raw_mape_pct,
       round(100*avg(abs(adjusted-prompt_tokens)::numeric/prompt_tokens),2) as candidate_mape_pct,
       count(*) filter (where adjusted < prompt_tokens) as underestimates,
       max(greatest(prompt_tokens-adjusted,0)) filter (where raw is not null) as worst_shortfall
from scored group by 1,2,3,4,5,6,7,factor order by 1,2,3;
