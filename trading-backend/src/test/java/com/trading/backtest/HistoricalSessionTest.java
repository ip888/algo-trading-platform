package com.trading.backtest;

import com.trading.api.model.Bar;
import com.trading.config.Config;
import com.trading.risk.TradePosition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HistoricalSessionTest {
    private static final Instant EARLY = Instant.parse("2026-12-24T17:45:00Z");

    @Test
    void earlyClosePreservesConfiguredLeadAndInclusiveCutoff() {
        var session = HistoricalSession.at(EARLY);
        assertEquals(EARLY, session.deadline("15:45"));
        assertEquals(session.open(), session.deadline("10:00"));
        assertFalse(session.entryCutoffReached(EARLY.minusSeconds(2701), "15:45", 45));
        assertTrue(session.entryCutoffReached(EARLY.minusSeconds(2700), "15:45", 45));
        assertTrue(session.containsBar(EARLY, session.close()));
        assertFalse(session.containsBar(session.open().minusSeconds(60), session.open()));
        assertFalse(session.isOpen(session.close()));
        assertThrows(IllegalArgumentException.class, () -> session.deadline("16:00"));
    }

    @Test
    void handlesDstAndExchangeExceptionsWithoutLookingAheadAtTape() {
        assertEquals(Instant.parse("2025-07-03T17:00:00Z"),
            HistoricalSession.at(Instant.parse("2025-07-03T14:00:00Z")).close());
        assertEquals(Instant.parse("2026-11-27T18:00:00Z"),
            HistoricalSession.at(Instant.parse("2026-11-27T14:00:00Z")).close());
        assertEquals(Instant.parse("2026-07-02T20:00:00Z"),
            HistoricalSession.at(Instant.parse("2026-07-02T14:00:00Z")).close());
        for (String day : List.of("2025-01-09", "2026-07-03", "2026-12-25", "2026-12-26")) {
            var noon = Instant.parse(day + "T17:00:00Z");
            assertFalse(HistoricalSession.at(noon).isOpen(noon));
        }
    }

    private WalkForwardBacktestHarness harness(Path dir, Instant now) {
        var config = new Config() {
            @Override public boolean isEodExitEnabled() { return true; }
            @Override public String getEodExitTime() { return "15:45"; }
            @Override public boolean isTimeDecayExits() { return true; }
            @Override public double getFlatPositionHours() { return 1.0; }
            @Override public double getFlatPositionThreshold() { return 0.4; }
        };
        return new WalkForwardBacktestHarness(config, dir, now);
    }

    @Test
    void replayClockDropsOutOfSessionBarsAndRejectsStaleExecutionPrices(@TempDir Path dir) {
        var h = harness(dir, EARLY);
        var session = HistoricalSession.at(EARLY);
        h.getReplayClient().loadBars("TEST", "15Min", List.of(
            new Bar(session.open().minusSeconds(900), 99, 99, 99, 99, 500),
            new Bar(EARLY, 100, 100, 100, 100, 500),
            new Bar(session.close(), 101, 101, 101, 101, 500)));
        h.getReplayClient().loadBars("TEST", "1Min", List.of(
            new Bar(EARLY.minusSeconds(600), 102, 102, 102, 102, 500)));
        assertEquals(List.of(session.close()), h.stepTimestamps(List.of("TEST"),
            session.open().minusSeconds(900), session.close().plusSeconds(1800)));
        assertTrue(Double.isNaN(h.executionPrice("TEST", session, EARLY)));
    }

    @Test
    void flatTimeDecayCannotReleaseCapitalAheadOfStop(@TempDir Path dir) {
        var now = EARLY.minusSeconds(900);
        var h = harness(dir, now);
        h.openPositionForTest("TEST", new TradePosition("TEST", 100, 1, 99, 105, now.minusSeconds(3600)), "ORB");
        h.checkExit("TEST", 100, now);
        assertTrue(h.closedTradesForTest().isEmpty());
        assertEquals(1, h.getLastRunGateBlockCounts().get("time decay deferred by broker protection"));
        h.getReplayClient().loadBars("TEST", "1Min", List.of(new Bar(now, 100, 100, 98, 100, 500)));
        assertTrue(h.scanIntrabarExit("TEST", now, now.plusSeconds(60)));
        assertEquals("STOP_LOSS", h.closedTradesForTest().getFirst().exitReason());
    }

    @Test
    void eodActsOnFirstCompletedMinuteAndMissingCloseCannotInventFill(@TempDir Path dir) {
        var start = EARLY.minusSeconds(60);
        var h = harness(dir, start);
        h.openPositionForTest("TEST", new TradePosition("TEST", 100, 1, 99, 105, start), "ORB");
        h.getReplayClient().loadBars("TEST", "1Min", List.of(new Bar(start, 100, 100, 100, 100, 500)));
        assertTrue(h.scanIntrabarExit("TEST", start, EARLY));
        assertEquals("EOD_EXIT", h.closedTradesForTest().getFirst().exitReason());
        assertEquals(EARLY, h.closedTradesForTest().getFirst().exitTime());
        h.openPositionForTest("GAP", new TradePosition("GAP", 100, 1, 99, 105, start), "ORB");
        assertThrows(IllegalStateException.class, () -> h.finishWindow(start, EARLY.plusSeconds(1800)));
        assertEquals(1, h.closedTradesForTest().size());
    }

    @Test
    void sparseClockDrainsEarlyCloseTailWithoutBorrowingNextSession(@TempDir Path dir) {
        var lastStep = EARLY.minusSeconds(900);
        var nextOpen = Instant.parse("2026-12-28T14:30:00Z");
        var h = harness(dir, lastStep);
        h.openPositionForTest("TEST", new TradePosition("TEST", 100, 1, 99, 105, lastStep), "ORB");
        h.getReplayClient().loadBars("TEST", "1Min", List.of(
            new Bar(EARLY.minusSeconds(60), 100, 100, 100, 100, 500),
            new Bar(nextOpen, 98, 98, 98, 98, 500)));
        h.finishPriorSession(lastStep);
        assertEquals("EOD_EXIT", h.closedTradesForTest().getFirst().exitReason());
        assertEquals(EARLY, h.closedTradesForTest().getFirst().exitTime());

        h.openPositionForTest("GAP", new TradePosition("GAP", 100, 1, 99, 105, lastStep), "ORB");
        h.getReplayClient().loadBars("GAP", "1Min", List.of(new Bar(nextOpen, 98, 98, 98, 98, 500)));
        assertThrows(IllegalStateException.class, () -> h.finishPriorSession(lastStep));
        assertEquals(1, h.closedTradesForTest().size());
    }

    @Test
    void endOfWindowUsesOnlyCompletedPrintAtRecordedTime(@TempDir Path dir) {
        var lastStep = EARLY.minusSeconds(3600);
        var end = lastStep.plusSeconds(960);
        var h = harness(dir, lastStep);
        for (String symbol : List.of("FIVE", "FIFTEEN")) {
            h.openPositionForTest(symbol, new TradePosition(symbol, 100, 1, 99, 105, lastStep), "ORB");
            h.getReplayClient().loadBars(symbol, "1Min", List.of(
                new Bar(lastStep.minusSeconds(60), 95, 95, 95, 95, 500),
                new Bar(end.minusSeconds(60), 98, 98, 98, 98, 500)));
        }
        h.getReplayClient().loadBars("FIVE", "5Min",
            List.of(new Bar(lastStep.plusSeconds(600), 101, 101, 101, 101, 500)));
        h.getReplayClient().loadBars("FIFTEEN", "15Min",
            List.of(new Bar(lastStep, 102, 102, 102, 102, 500)));
        h.finishWindow(lastStep, end);
        assertEquals(2, h.closedTradesForTest().size());
        for (var trade : h.closedTradesForTest()) {
            assertEquals(end.minusSeconds(60), trade.exitTime());
            assertEquals("FIVE".equals(trade.symbol()) ? 101.0 : 102.0, trade.exitPrice());
        }
    }

    @Test
    void missingFinalMinuteCannotBeReplacedWithOldOrBoundaryBar(@TempDir Path dir) {
        var lastStep = EARLY.minusSeconds(3600);
        var end = lastStep.plusSeconds(600);
        var h = harness(dir, lastStep);
        h.openPositionForTest("TEST", new TradePosition("TEST", 100, 1, 99, 105, lastStep), "ORB");
        h.getReplayClient().loadBars("TEST", "1Min", List.of(
            new Bar(lastStep, 100, 100, 100, 100, 500),
            new Bar(end.minusSeconds(60), 98, 98, 98, 98, 500)));
        assertThrows(IllegalStateException.class, () -> h.finishWindow(lastStep, end));
        assertTrue(h.closedTradesForTest().isEmpty());
    }
}
