package dev.kualu.llm.tools;

import dev.kualu.llm.ToolCall;

import java.util.List;

/**
 * Which tool calls of a turn need the user's consent, and how to get it
 * (spec react-agent-turn-loop S2.5).
 */
public interface ToolPermissions {

    /** Every tool runs without asking. */
    ToolPermissions ALLOW_ALL = new ToolPermissions() {
        @Override
        public boolean asks(String toolName) {
            return false;
        }

        @Override
        public List<Answer> ask(List<ToolCall> calls) {
            throw new IllegalStateException("nothing asks for permission");
        }
    };

    /** @param reason what the model is told about a denied call; {@code null} for the standard wording */
    record Answer(boolean allowed, String reason) {

        public static final Answer ALLOW = new Answer(true, null);
        public static final Answer DENY = new Answer(false, null);

        public static Answer deny(String reason) {
            return new Answer(false, reason);
        }
    }

    /**
     * Whether a call of this tool has to wait for the user. Checked for every call, so consent
     * given earlier in the turn can count. A failure is treated as {@code true}.
     */
    boolean asks(String toolName);

    /**
     * Asks about all calls of one model round and waits. None of the round's calls has run yet.
     * Called on the turn's own thread. An exception ends the turn and reaches the caller
     * unchanged.
     *
     * @return one answer per call, in order
     */
    List<Answer> ask(List<ToolCall> calls);
}
