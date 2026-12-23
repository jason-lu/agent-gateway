package dev.kualu.llm.tools;

import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.memory.ConversationMemory;

import java.util.List;
import java.util.function.Consumer;

/**
 * Runs one user turn: asks the model, runs the tools it calls, and repeats until it answers.
 * {@link ToolLoop} describes the memory contract every implementation keeps. All
 * callbacks have returned by the time {@code run} does.
 */
public interface TurnRunner {

    /**
     * Runs a turn without streaming.
     *
     * @param images URLs / {@code data:} URIs for vision models; may be {@code null} or empty
     * @return everything the model said across tool rounds
     */
    String run(ConversationMemory memory, String userContent, List<String> images);

    /**
     * Runs a turn, streaming text to {@code onDelta} and tool lifecycle events to
     * {@code onTool} as they happen (both may be {@code null}). An exception from either
     * ends the turn and reaches the caller unchanged.
     */
    String run(ConversationMemory memory, String userContent, List<String> images, Consumer<String> onDelta,
            Consumer<ToolEvent> onTool);
}
