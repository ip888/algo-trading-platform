package com.trading.analysis;

import com.trading.api.model.Bar;
import com.trading.analysis.EntryRegimePolicy.Decision;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static com.trading.analysis.DecisionCycle.Outcome.*;
import static com.trading.analysis.MarketRegimeDetector.MarketRegime.*;
import static org.junit.jupiter.api.Assertions.*;

class DecisionCycleTest {
    private final Instant at = Instant.parse("2026-12-29T15:45:21Z");
    private final Instant cut = at.minusSeconds(21);
    private final DecisionCycle ready = DecisionCycle.at(at, new Decision(RANGE_BOUND, true));
    private final DecisionCycle.Cursor cursor = new DecisionCycle.Cursor(Instant.EPOCH);
    private Bar bar(int age) { return new Bar(cut.minusSeconds(age), 10, 11, 9, 10, 15); }

    @Test void syntheticRangeNeverCreatesAPhantomBuyOrConsumesAnEvent() {
        var blocked = DecisionCycle.at(at, new Decision(RANGE_BOUND, false));
        assertEquals(DecisionCycle.Phase.WAIT_DATA, blocked.phase());
        assertEquals(DecisionCycle.Phase.EXIT_ONLY, DecisionCycle.at(at, new Decision(HIGH_VOLATILITY, true)).phase());
        assertThrows(IllegalStateException.class, () -> blocked.signal(() -> "BUY"));
        assertEquals(WAIT_BAR, blocked.next("S", List.of(bar(60)), at, cursor).outcome());
        assertEquals(NEW_BAR, ready.next("S", List.of(bar(60)), at, cursor).outcome());
    }

    @Test void lateCorrectionAndSecondStrategyCannotReenterSameEvent() {
        var batch = List.of(bar(120),bar(60),bar(0));
        assertEquals(bar(60), ready.next("S",batch,at,cursor).bar());
        var updated = new Bar(cut.minusSeconds(60), 10, 11, 9, 11, 30);
        assertEquals(REPEATED, ready.next("S",List.of(updated),at,cursor).outcome());
        assertEquals(REPEATED, ready.next("S",List.of(bar(120)),at,cursor).outcome());
        assertEquals(NEW_BAR, ready.next("OTHER",batch,at,cursor).outcome());
        var next = DecisionCycle.at(at.plusSeconds(60),new Decision(WEAK_BULL,true));
        assertEquals(NEW_BAR, next.next("S",batch,at.plusSeconds(60),cursor).outcome());
    }

    @Test void restartAndSlowScanDoNotConsumeLaterOrPreBootSignals() {
        var restarted = new DecisionCycle.Cursor(at.minusSeconds(10));
        assertEquals(REPEATED, ready.next("S",List.of(bar(60)),at,restarted).outcome());
        var after = at.plusSeconds(70);
        var batch = List.of(bar(60),bar(0),bar(-60));
        assertEquals(bar(60),ready.next("S",batch,after,cursor).bar());
        assertEquals(NEW_BAR,DecisionCycle.at(after,new Decision(WEAK_BULL,true))
            .next("S",batch,after,restarted).outcome());
    }

    @Test void faultsAreLocalAndNeverFilledForward() {
        assertEquals(STALE_BAR,ready.next("A",List.of(bar(360)),at,cursor).outcome());
        assertEquals(INVALID_BAR,ready.next("A",List.of(bar(60),bar(-60)),at,cursor).outcome());
        assertEquals(INVALID_BAR,ready.next("A",List.of(bar(60),bar(60)),at,cursor).outcome());
        assertEquals(WAIT_BAR,ready.next("A",List.of(bar(0)),at,cursor).outcome());
        assertEquals(NEW_BAR,ready.next("B",List.of(bar(60)),at,cursor).outcome());
    }

    @Test void indicatorReadsShareOneFrontierAndNeverLeakItIntoRiskChecks() {
        assertNull(DecisionCycle.frontier());
        assertThrows(IllegalStateException.class, () -> ready.signal(() -> {
            assertEquals(cut,DecisionCycle.frontier());
            for (int width : new int[]{1,5,15,60}) {
                String name = width == 60 ? "1Hour" : width + "Min";
                var first = bar(width*60);
                assertEquals(List.of(first),DecisionCycle.history(List.of(first,bar(0)),name));
            }
            throw new IllegalStateException("signal calculation");
        }));
        assertNull(DecisionCycle.frontier());
        assertEquals(Instant.parse("2026-03-09T04:00:00Z"),
            DecisionCycle.end(Instant.parse("2026-03-08T05:00:00Z"), "1Day"));
    }

    @Test void duplicateAndDelayedPollingGivesOneDecisionPerAvailableClosedEvent() {
        Instant open = Instant.parse("2026-12-29T14:30:00Z");
        int decisions = 0;
        for (int minute=1; minute<390; minute++) {
            Instant start = open.plusSeconds((minute-1)*60L);
            var b = new Bar(start, 10, 11, 9, 10, 20);
            for (int offset : new int[]{1, 25, 59}) {
                Instant poll = start.plusSeconds(60 + offset);
                var cycle = DecisionCycle.at(poll, new Decision(WEAK_BULL,true));
                if (cycle.next("S",List.of(b),poll,cursor).outcome()==NEW_BAR) decisions++;
            }
        }
        assertEquals(389,decisions);
    }
}
