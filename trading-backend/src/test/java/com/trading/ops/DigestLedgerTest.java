package com.trading.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.api.BrokerClient;
import com.trading.config.Config;
import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DigestLedgerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final LocalDate FIRST = LocalDate.of(2026, 12, 3);
    private static final LocalDate LAST = LocalDate.of(2026, 12, 18);
    private final BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final Config config = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private TradeDatabase db;
    private DailyCloseJob job;

    @BeforeEach void setUp(@TempDir Path dir) {
        db = new TradeDatabase(dir.resolve("digest.db").toString());
        when(config.getDigestGapAlertUsd()).thenReturn(1.0);
        job = new DailyCloseJob(db, broker, config, "alpaca");
    }

    @AfterEach void close() { db.close(); }

    private String snapshot(LocalDate date) {
        String json = """
            {"date":"%s","trades":0,"dbNetPnL":0.0,"wins":0,"winRate":0.0,"scalpTrades":0,
             "bySource":{},"byExitReason":{},"bySymbol":{},"openPositions":0,"comparable":true,
             "equity":1002.0,"lastEquity":1000.0,"brokerEquityDelta":2.0,"gap":-2.0,
             "alerts":["DB P&L differs from Alpaca equity change by $-2.00 (limit $1.00)","coverage warning"],
             "notes":["Quiet day (0 trades)","operator note"],
             "fillCorrections":[{"symbol":"XYZ"}],"fillCorrectionsSkipped":["qty mismatch"]}
            """.formatted(date);
        db.saveBotState("digest:" + date, json);
        return json;
    }

    private void closeTrade(String symbol, String brokerName, Instant exit, double price) {
        db.recordTradeWithContext(symbol, "SCALP", "MAIN", brokerName, exit.minusSeconds(120),
                100, 1, 99, 102, "WEAK_BULL", 10, 0.5);
        db.closeTrade(symbol, exit, price, 0, brokerName, "time_decay");
    }

    @Test void lateExitsRefreshAllReadPathsWithoutChangingCloseEvidenceOrCallingBroker() throws Exception {
        String first = snapshot(FIRST);
        String latest = snapshot(LAST);
        db.saveBotState("digest:latest", latest);
        assertEquals("UNCHANGED", JSON.readTree(job.loadDigest("latest")).get("tradeSummaryStatus").asText());
        Instant boundary = LAST.plusDays(1).atStartOfDay(ET).toInstant();
        closeTrade("ORCL", "alpaca", FIRST.atStartOfDay(ET).toInstant(), 98);
        closeTrade("XLE", "alpaca", boundary.minusNanos(1), 102);
        closeTrade("OTHER", "alpaca", boundary, 105);
        closeTrade("FOREIGN", "another", boundary.minusSeconds(1), 103);

        var history = job.loadHistory(2);
        assertEquals(2, history.size());
        assertEquals(List.of(history.getFirst()), job.loadHistory(1));
        var xle = JSON.readTree(history.getFirst());
        assertEquals(xle, JSON.readTree(job.loadDigest("latest")));
        assertEquals(xle, JSON.readTree(job.loadDigest(LAST.toString())));
        assertEquals("UPDATED_FROM_DB", xle.path("tradeSummaryStatus").asText());
        assertEquals(0, xle.at("/originalTradeSummary/trades").intValue());
        assertEquals(-2.0, xle.at("/originalTradeSummary/gap").doubleValue());
        assertEquals(1, xle.get("trades").intValue());
        assertEquals(1, xle.get("wins").intValue());
        assertEquals(100, xle.get("winRate").doubleValue());
        assertEquals(1, xle.get("scalpTrades").intValue());
        assertEquals(2.0, xle.at("/bySymbol/XLE/net").doubleValue());
        assertEquals(1, xle.at("/bySource/SCALP/wins").intValue());
        assertEquals(1, xle.at("/byStrategyRegime/SCALP@WEAK_BULL/trades").intValue());
        assertEquals(2, xle.at("/byStrategyRegime/SCALP@WEAK_BULL/fillPnlUsd").doubleValue());
        assertEquals(189.9, xle.at("/byStrategyRegime/SCALP@WEAK_BULL/meanAfter10Bps").doubleValue(),1e-8);
        assertEquals(1, xle.at("/byExitReason/time_decay/n").intValue());
        assertEquals(0, xle.get("gap").doubleValue());
        assertEquals(1002, xle.get("equity").doubleValue());
        assertEquals("XYZ", xle.at("/fillCorrections/0/symbol").asText());
        assertEquals("qty mismatch", xle.at("/fillCorrectionsSkipped/0").asText());
        assertEquals(List.of("coverage warning"), JSON.convertValue(xle.get("alerts"), List.class));
        assertEquals(List.of("operator note"), JSON.convertValue(xle.get("notes"), List.class));
        var orcl = JSON.readTree(history.getLast());
        assertEquals(-2, orcl.at("/bySymbol/ORCL/net").doubleValue());
        assertEquals(-4, orcl.get("gap").doubleValue());
        assertEquals(2, orcl.get("alerts").size());
        assertEquals(first, db.loadBotState("digest:" + FIRST));
        assertEquals(latest, db.loadBotState("digest:latest"));
        assertEquals(latest, db.loadBotState("digest:" + LAST));
        verifyNoInteractions(broker);
    }

    @Test void repricingWithSameCountChangesWinsAndGapWithoutInventingEquity() throws Exception {
        closeTrade("XLE", "alpaca", FIRST.atTime(15, 30).atZone(ET).toInstant(), 102);
        var stored = JSON.createObjectNode().put("date", FIRST.toString()).put("trades", 1)
                .put("dbNetPnL", 2.0).put("wins", 1).put("historical", true);
        db.saveBotState("digest:" + FIRST, stored.toString());
        var trade = db.getClosedTradesBetween("alpaca", FIRST.atStartOfDay(ET).toInstant(),
                FIRST.plusDays(1).atStartOfDay(ET).toInstant()).getFirst();
        db.updateTradeFills(trade.id(), 101, 99, -2);
        var view = JSON.readTree(job.loadDigest(FIRST.toString()));
        assertEquals(-2, view.get("dbNetPnL").doubleValue());
        assertEquals(0, view.get("wins").intValue());
        assertFalse(view.has("gap"));
        assertFalse(view.has("brokerEquityDelta"));
        assertFalse(view.get("comparable").booleanValue());
        assertEquals(2, view.at("/originalTradeSummary/dbNetPnL").doubleValue());
        verifyNoInteractions(broker);
    }

    @Test void unavailableLedgerRetainsSnapshotWithExplicitWarning() throws Exception {
        var broken = mock(TradeDatabase.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(broken.loadBotState("digest:latest")).thenReturn(snapshot(LAST));
        when(broken.getClosedTradesBetween(anyString(), any(), any())).thenThrow(new IllegalStateException());
        var report = JSON.readTree(new DailyCloseJob(broken, broker, config, "alpaca").loadDigest("latest"));
        assertEquals("LEDGER_UNAVAILABLE", report.path("tradeSummaryStatus").asText());
        assertEquals(-2, report.get("gap").doubleValue());
        assertEquals(3, report.get("alerts").size());
        verifyNoInteractions(broker);
    }

    @Test void historicalRetryPreservesTheOriginalAccountAndFillAudit() throws Exception {
        LocalDate old = LocalDate.of(2020, 12, 3);
        String original = snapshot(old);
        closeTrade("ORCL", "alpaca", old.atTime(10, 0).atZone(ET).toInstant(), 103);
        when(broker.getOrderHistory(null, 500)).thenReturn(JSON.readTree("[]"));
        var retry = job.runFor(old);
        assertEquals(1, retry.get("trades"));
        assertEquals(1.0, retry.get("gap"));
        assertEquals(1002.0, retry.get("equity"));
        assertEquals(List.of("qty mismatch"), retry.get("fillCorrectionsSkipped"));
        assertEquals(1, ((List<?>) retry.get("retryFillCorrectionsSkipped")).size());
        assertEquals(original, db.loadBotState("digest:" + old));
        verify(broker).getOrderHistory(null, 500);
        verifyNoMoreInteractions(broker);
    }
}
