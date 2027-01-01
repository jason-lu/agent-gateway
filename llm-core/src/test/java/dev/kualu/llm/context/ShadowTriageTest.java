package dev.kualu.llm.context;

import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.metrics.TurnTimings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ShadowTriageTest {
    @AfterEach void clear() { TurnTimings.clear(); }

    @Test void failedProjectionStillRecordsUsageWithoutRetainingExceptionText() {
        TurnTimings turn = TurnTimings.begin();
        var call = ShadowTriage.measure(ContextTriage.Role.CODER, turn, "run-1", () -> "model",
                () -> { throw new IllegalArgumentException("private prompt"); }, "TEST_TRIAGE_");
        call.reported(new TokenUsage(120, 20, 140, 0, 32));
        call.reported(new TokenUsage(120, 22, 142, 0, 32));
        assertEquals("UNAVAILABLE", call.measurement.decision());
        assertEquals("projection-error", call.measurement.reason());
        assertFalse(call.measurement.toString().contains("private prompt"));
        assertEquals(22, turn.drainTriage().getFirst().usage().completionTokens());
        assertNull(turn.tokenUsage());
        assertTrue(turn.drainTriage().isEmpty());
    }

    @Test void classifiedFailuresUseOnlyBoundedLabels() {
        for (var issue : ShadowTriage.Issue.values()) {
            var call = ShadowTriage.measure(ContextTriage.Role.CODER, null, "run", () -> "model",
                    () -> { throw new ShadowTriage.ProjectionFailure(issue); }, "TEST_TRIAGE_");
            assertEquals(issue.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-'),
                    call.measurement.reason());
        }
    }

    @Test void distinctInvocationIdsAndNoPayloadRetention() {
        TurnTimings turn = TurnTimings.begin();
        for (int i = 0; i < 2; i++) {
            ShadowTriage.measure(ContextTriage.Role.MAIN, turn, null, () -> "model",
                    () -> new ShadowTriage.Input(List.of(ChatMessage.user("private prompt")), 0, 0),
                    "TEST_TRIAGE_");
        }
        var events = turn.drainTriage();
        assertNotEquals(events.getFirst().measurement.invocationId(), events.getLast().measurement.invocationId());
        assertFalse(events.getFirst().measurement.toString().contains("private prompt"));
        assertEquals("UNCHANGED", events.getFirst().measurement.decision());
        assertNull(events.getFirst().usage());
    }
}
