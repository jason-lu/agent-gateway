package dev.kualu.web;

import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/** The same full-stack turn with the chat on AgentScope's agent loop (spec react-agent-turn-loop R2). Prompts have their own test. */
@TestPropertySource(properties = {"llm.turn-loop=react-agent", "agent.tools.permissions.enabled=false"})
@Import(MultiAgentRuntimeTest.FakeExec.class)
class MultiAgentReactLoopTest extends MultiAgentRuntimeTest {
}
