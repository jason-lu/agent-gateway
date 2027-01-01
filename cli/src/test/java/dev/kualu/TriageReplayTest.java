package dev.kualu;

import dev.kualu.llm.*;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.List;
import java.util.ArrayList;
import static org.junit.jupiter.api.Assertions.*;

class TriageReplayTest {
    @Test void offlineEvidenceSurvivesEveryFixtureAndStaysInsideBudget() {
        for (var f : TriageReplay.examples()) {
            var p = TriageReplay.replay(f, true, null, null);
            assertTrue(p.original().evidence(), f.id());
            assertTrue(p.selected().evidence(), f.id());
            assertTrue(p.after() <= f.budget().target());
            assertTrue(p.after() < p.before());
            assertEquals("offline", p.selected().verdict());
            assertNull(p.selected().cost());
        }
    }

    @Test void replayIsPairedAndDoesNotExecuteRequestedTools() {
        var fixture = TriageReplay.examples().getFirst();
        List<List<ChatMessage>> seen = new ArrayList<>();
        var rates = new TriageReplay.Rates(BigDecimal.TEN, BigDecimal.ONE, BigDecimal.valueOf(20));
        var pair = TriageReplay.replay(fixture, false, messages -> {
            seen.add(messages);
            return messages.equals(fixture.messages())
                    ? new AssistantTurn("jade", List.of(), new TokenUsage(100, 8, 108, 0, 60))
                    : new AssistantTurn("", List.of(new ToolCall("x", "test", "{}")));
        }, rates);
        assertEquals(2, seen.size());
        assertEquals(fixture.messages(), seen.getLast());
        assertEquals("pass", pair.original().verdict());
        assertEquals("divergent-tool", pair.selected().verdict());
        assertEquals(0, new BigDecimal("0.000620").compareTo(pair.original().cost()));
        var totals = new TriageReplay.Totals();
        totals.add(pair.original());
        totals.add(pair.selected());
        assertNull(totals.perSuccess());
    }

    @Test void failedCallsContributeToCostPerSuccess() {
        var totals = new TriageReplay.Totals();
        totals.add(new TriageReplay.Arm(true, "pass", null, BigDecimal.TEN, 0));
        totals.add(new TriageReplay.Arm(true, "fail", null, BigDecimal.ONE, 0));
        assertEquals(BigDecimal.valueOf(11), totals.perSuccess());
    }
}
