package dev.kualu.llm.agents;

import java.time.Duration;

/**
 * Delegation limits for one orchestrator turn (spec agentscope-migration S2.11):
 * nesting depth, concurrent sub-agents, and the wall-clock budget of the turn.
 * Enforced by the delegation runtime (P4.2).
 */
public record MultiAgentLimits(int maxDepth, int maxConcurrent, Duration turnBudget) {

    public static final MultiAgentLimits DEFAULTS = new MultiAgentLimits(2, 3, Duration.ofSeconds(300));

    public MultiAgentLimits {
        if (maxDepth < 1) {
            throw new IllegalArgumentException("multi-agent max-depth must be at least 1: " + maxDepth);
        }
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("multi-agent max-concurrent must be at least 1: " + maxConcurrent);
        }
        if (turnBudget == null || turnBudget.isZero() || turnBudget.isNegative()) {
            throw new IllegalArgumentException("multi-agent turn-budget must be positive: " + turnBudget);
        }
    }
}
