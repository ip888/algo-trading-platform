package com.trading.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.api.BrokerClient;
import com.trading.config.Config;
import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DisplayName("DailyCloseJob — fill re-pricing, persisted digest, gap alert")
class DailyCloseJobTest {

    private static final String DB = "test-daily-close.db";
    private static final ObjectMapper M = new ObjectMapper();
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final LocalDate DAY = LocalDate.now(ET); // 'today' so the broker comparison applies

    private List<TradeDatabase.EvaluationBucket> buckets = new ArrayList<>();
    private TradeDatabase db;
    private BrokerClient client;
    private Config cfg;
    private DailyCloseJob job;

    @BeforeEach
    void setUp() throws Exception {
        new File(DB).delete();
        db = new TradeDatabase(DB) {
            @Override public List<EvaluationBucket> loadEvaluationBuckets(Instant from, Instant to) {
                return buckets.stream().filter(b -> !b.bucketStart().isBefore(from) && b.bucketStart().isBefore(to)).toList();
            }
        };
        client = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        cfg = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(cfg.getDigestGapAlertUsd()).thenReturn(1.0);
        when(client.getPositions()).thenReturn(List.of());
        when(client.getMarketCalendar(any())).thenAnswer(call -> {
            LocalDate date = call.getArgument(0);
            return M.readTree("[{\"date\":\"" + date + "\",\"open\":\"09:30\",\"close\":\"16:00\"}]");
        });
        when(cfg.isNoTradeOpenWindowEnabled()).thenReturn(true);
        when(cfg.getNoTradeOpenWindowMinutes()).thenReturn(45);
        Instant first = DAY.atTime(10, 15).atZone(ET).toInstant();
        for (int i = 0; i < 69; i++) {
            Instant t = first.plusSeconds(i * 300L);
            buckets.add(new TradeDatabase.EvaluationBucket(t, "alpaca", "ALPACA", 5, 0, 9, 9, 0, 0, 0, t.plusSeconds(250)));
        }
        job = new DailyCloseJob(db, client, cfg, "alpaca");
    }

    @AfterEach void tearDown() { db.close(); new File(DB).delete(); }

    private void seedTrade(Instant entry, Instant exit, double ePx, double xPx) {
        db.recordTradeWithContext("AAPL", "MACD", "MAIN", "alpaca", entry, ePx, 1.0, ePx * 0.99, ePx * 1.02,
            "WEAK_BULL", 10.0, 0.5);
        db.setEntryReason("AAPL", "alpaca", "MACD | MTF Direct Buy | regime=WEAK_BULL vix=10.0 sl=1 tp=2");
        db.closeTrade("AAPL", exit, xPx, 0.0, "alpaca", "time_decay");
    }

    private void account(double equity, double last) throws Exception {
        when(client.getAccount()).thenReturn(M.readTree("{\"equity\":\"" + equity + "\",\"last_equity\":\"" + last + "\"}"));
    }

    @Test
    @DisplayName("re-prices from real fills, persists the digest, and reports no alert when DB matches the broker")
    void digest_matchesBroker_noAlert() throws Exception {
        Instant entry = ZonedDateTime.of(DAY.atTime(10, 0), ET).toInstant();
        Instant exit = entry.plusSeconds(3600);
        seedTrade(entry, exit, 100.00, 101.00);                       // decision-time quote: +1.00
        when(client.getOrderHistory(null, 500)).thenReturn(M.readTree(
            "[{\"symbol\":\"AAPL\",\"side\":\"buy\",\"filled_qty\":\"1\",\"filled_avg_price\":\"100.10\",\"filled_at\":\"" + entry.plusSeconds(1) + "\"},"
          + "{\"symbol\":\"AAPL\",\"side\":\"sell\",\"filled_qty\":\"1\",\"filled_avg_price\":\"100.90\",\"filled_at\":\"" + exit + "\"}]"));
        account(1000.80, 1000.00);                                    // broker truth: +0.80

        var d = job.runFor(DAY);

        assertEquals(1, d.get("trades"));
        assertEquals(0.80, (double) d.get("dbNetPnL"), 0.005, "DB now equals the real-fill P&L");
        assertEquals(0.0, (double) d.get("gap"), 0.01);
        assertTrue(((List<?>) d.get("alerts")).isEmpty());
        assertNotNull(job.loadDigest(DAY.toString()), "digest persisted");
        assertNotNull(job.loadDigest("latest"));
        assertTrue(((java.util.Map<?, ?>) d.get("bySource")).containsKey("MTF Direct Buy"), "attribution from entry_reason");
    }

    @Test
    @DisplayName("a flat day whose DB P&L is >$1 off the broker raises an alert")
    void gapAboveLimit_alerts() throws Exception {
        Instant entry = ZonedDateTime.of(DAY.atTime(10, 0), ET).toInstant();
        seedTrade(entry, entry.plusSeconds(3600), 100.00, 103.00);    // DB says +3.00, no fills to correct it
        when(client.getOrderHistory(null, 500)).thenReturn(M.readTree("[]"));
        account(1000.50, 1000.00);

        var d = job.runFor(DAY);

        assertEquals(1, ((List<?>) d.get("alerts")).size());
    }

    @Test
    @DisplayName("a position still open after the close raises an alert and is not compared")
    void openPositionAfterClose_alerts() throws Exception {
        when(client.getOrderHistory(null, 500)).thenReturn(M.readTree("[]"));
        when(client.getPositions()).thenReturn(List.of(new com.trading.api.model.Position("SPY", 1, 700, 699, 1)));
        account(1000, 1000);

        var d = job.runFor(DAY);

        assertEquals(false, d.get("comparable"));
        assertEquals(1, ((List<?>) d.get("alerts")).size());
    }

    @Test
    @DisplayName("a quiet day (few trades, many blocks) gets an explanatory note, not an alert")
    void quietDay_getsExplanatoryNote() throws Exception {
        when(client.getOrderHistory(null, 500)).thenReturn(M.readTree("[]"));
        account(1000.0, 1000.0); // flat day, no trades
        for (int i = 0; i < 5; i++) {
            db.saveBlockedEntry("SPY", "MAIN", "market breadth too low", 500.0, "WEAK_BULL", 10.0);
        }
        for (int i = 0; i < 2; i++) {
            db.saveBlockedEntry("QQQ", "MAIN", "lunch blackout 11:30-13:00 ET", 700.0, "WEAK_BULL", 10.0);
        }

        var d = job.runFor(DAY);

        assertTrue(((List<?>) d.get("alerts")).isEmpty(), "a correctly-blocking gate is not itself a problem");
        var notes = (List<?>) d.get("notes");
        assertEquals(1, notes.size());
        assertTrue(notes.get(0).toString().contains("market breadth too low"));
        assertTrue(notes.get(0).toString().contains("5x"));
    }

    @Test
    @DisplayName("a normal trading day (3+ trades) gets no note even if some entries were blocked")
    void normalDay_getsNoNote() throws Exception {
        Instant entry = ZonedDateTime.of(DAY.atTime(10, 0), ET).toInstant();
        for (int i = 0; i < 3; i++) seedTrade(entry.plusSeconds(i * 100), entry.plusSeconds(3600 + i * 100), 100.0, 101.0);
        when(client.getOrderHistory(null, 500)).thenReturn(M.readTree("[]"));
        db.saveBlockedEntry("SPY", "MAIN", "market breadth too low", 500.0, "WEAK_BULL", 10.0);
        account(1003.0, 1000.0);

        var d = job.runFor(DAY);

        assertTrue(((List<?>) d.get("notes")).isEmpty());
    }

    private Map<String, Object> zeroTradeDigest() throws Exception {
        when(client.getOrderHistory(null, 500)).thenReturn(M.readTree("[]"));
        account(1000.0, 1000.0);
        return job.runFor(DAY);
    }

    private Map<?, ?> coverage(Map<String, Object> digest) {
        return (Map<?, ?>) digest.get("evaluationCoverage");
    }

    @Test
    void fourBlocksWithHealthyCoverage_doNotRaiseAnOutageAlert() throws Exception {
        for (int i = 0; i < 4; i++) db.saveBlockedEntry("AMD", "MAIN", "intraday downtrend", 500, "WEAK_BULL", 10);
        var digest = zeroTradeDigest();
        assertTrue(((List<?>) digest.get("alerts")).isEmpty());
        assertEquals("covered", coverage(digest).get("status"));
        assertEquals(69, coverage(digest).get("coveredBuckets"));
        assertEquals(621, coverage(digest).get("holds"));
    }

    @Test
    void missingMiddleAndTrailingBuckets_reportLongestGapAndLastCompletion() throws Exception {
        buckets.removeLast();
        buckets.subList(4, 7).clear();
        var digest = zeroTradeDigest();
        var coverage = coverage(digest);
        assertEquals("missing_cycle_evidence", coverage.get("status"));
        assertEquals(15, coverage.get("longestUncoveredMinutes"));
        assertEquals(buckets.getLast().lastCompleted().toString(), coverage.get("lastCompleted"));
        assertEquals(1, ((List<?>) digest.get("alerts")).size());
    }

    @Test
    void noEvidence_reportsUnknown() throws Exception {
        buckets.clear();
        assertEquals("telemetry_unavailable", coverage(zeroTradeDigest()).get("status"));
    }

    @Test
    void staleDataAndSymbolErrors_degradeCoveredSession() throws Exception {
        var b = buckets.removeFirst();
        buckets.add(new TradeDatabase.EvaluationBucket(b.bucketStart(), "alpaca", "ALPACA", 5, 0, 2, 1, 1, 2, 1, b.lastCompleted()));
        var report = coverage(zeroTradeDigest());
        assertEquals("degraded", report.get("status"));
        assertEquals(2, report.get("staleBars"));
    }

    @Test
    void confirmedHoliday_skipsScheduledJobAndHistoricalCoverage() throws Exception {
        var day = LocalDate.of(2026, 11, 26);
        when(client.getMarketCalendar(day)).thenReturn(M.readTree("[]"));
        job.tick(day.atTime(17, 0).atZone(ET));
        assertNull(job.loadDigest(day.toString()));
        assertEquals("market_closed", coverage(job.runFor(day)).get("status"));
    }

    @Test
    void earlyClose_usesBrokerSessionAndConfiguredOpeningWindow() throws Exception {
        var day = LocalDate.of(2026, 11, 27);
        when(client.getMarketCalendar(day)).thenReturn(M.readTree(
            "[{\"date\":\"2026-11-27\",\"open\":\"09:30\",\"close\":\"13:00\"}]"));
        job.tick(day.atTime(13, 9).atZone(ET));
        assertNull(job.loadDigest(day.toString()));
        job.tick(day.atTime(13, 10).atZone(ET));
        var coverage = M.readTree(job.loadDigest(day.toString())).get("evaluationCoverage");
        assertEquals(33, coverage.path("expectedBuckets").asInt());
        assertEquals(day.atTime(10, 15).atZone(ET).toInstant().toString(), coverage.path("windowStart").asText());
    }

    @Test
    void unexpectedCalendarDate_isUnknown() throws Exception {
        when(client.getMarketCalendar(DAY)).thenReturn(M.readTree(
            "[{\"date\":\"1999-01-01\",\"open\":\"09:30\",\"close\":\"16:00\"}]"));
        assertEquals("calendar_unknown", coverage(zeroTradeDigest()).get("status"));
    }

    @Test
    @DisplayName("zero trades AND zero blocked attempts on a scheduled blackout day raises no alert")
    void unexpectedSilence_exemptOnBlackoutDay() throws Exception {
        when(client.getOrderHistory(null, 500)).thenReturn(M.readTree("[]"));
        when(cfg.isEconomicCalendarBlackoutEnabled()).thenReturn(true);
        when(cfg.getEconomicBlackoutDates()).thenReturn(java.util.Set.of(DAY));
        account(1000.0, 1000.0);

        var d = job.runFor(DAY);

        assertTrue(((List<?>) d.get("alerts")).isEmpty(), "a deliberate blackout day is not itself a problem");
    }

    @Test
    @DisplayName("tick runs once after 16:10 ET on a weekday, never before, never on a weekend")
    void tick_schedule() throws Exception {
        when(client.getOrderHistory(null, 500)).thenReturn(M.readTree("[]"));
        account(1000, 1000);

        // fixed weekday for the schedule logic (tick() takes the clock as a parameter)
        var friday = LocalDate.of(2026, 9, 25);
        job.tick(ZonedDateTime.of(friday.atTime(15, 59), ET));
        assertNull(job.loadDigest(friday.toString()), "before 16:10 ET");

        job.tick(ZonedDateTime.of(friday.atTime(16, 11), ET));
        assertNotNull(job.loadDigest(friday.toString()));

        job.tick(ZonedDateTime.of(friday.atTime(16, 30), ET));
        verify(client, times(1)).getOrderHistory(null, 500); // second tick is a no-op

        var restarted = new DailyCloseJob(db, client, cfg, "alpaca");
        var evening = ZonedDateTime.of(friday.atTime(17, 0), ET);
        restarted.tick(evening);
        assertTrue(restarted.intraday(evening.toInstant()).containsKey("evaluated"));
        verify(client, times(1)).getOrderHistory(null, 500);
        verify(client, times(2)).getMarketCalendar(friday);

        var saturday = LocalDate.of(2026, 9, 26);
        job.tick(ZonedDateTime.of(saturday.atTime(17, 0), ET));
        assertNull(job.loadDigest(saturday.toString()));
    }

    @Test void missingPriorEquityDoesNotFabricateAFlatDay() throws Exception {
        when(client.getOrderHistory(null, 500)).thenReturn(M.readTree("[]"));
        when(client.getAccount()).thenReturn(M.readTree("{\"equity\":\"1000.0\"}"));
        var digest = job.runFor(DAY);
        assertEquals(false, digest.get("comparable"));
        assertEquals(1000.0, digest.get("equity"));
        assertFalse(digest.containsKey("lastEquity"));
        assertFalse(digest.containsKey("brokerEquityDelta"));
        assertFalse(digest.containsKey("gap"));
        assertTrue(digest.get("alerts").toString().contains("Incomplete broker equity snapshot"));
    }
}
