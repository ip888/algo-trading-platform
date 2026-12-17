package com.trading.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.config.Config;
import com.trading.ops.DailyCloseJob;
import com.trading.ops.WeeklyValidationJob;
import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Tests only an inactive process barrier; all database and broker calls are mocked. */
class BackgroundMutationScopeTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 4);

    private final TradeDatabase db = mock(TradeDatabase.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final Config config = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));

    private void assertAdmitted() throws InterruptedException {
        // A thread that owns an admitted operation must not be able to freeze
        // the barrier and wait for itself. Close any unexpected lease before
        // reporting a test failure so other tests cannot be contaminated.
        var lease = AlpacaClient.MUTATIONS.tryFreeze(Duration.ZERO);
        try {
            assertTrue(lease.isEmpty(), "background DB write escaped the admission scope");
            assertFalse(AlpacaClient.MUTATIONS.admissionClosed());
        } finally {
            lease.ifPresent(BrokerMutationBarrier.Lease::close);
        }
    }

    private void assertDeferred(Map<String, Object> result) {
        assertEquals(ResilientBrokerClient.BACKGROUND_MUTATION_DEFERRED, result.get("status"));
        assertEquals(false, result.get("success"));
        assertNotNull(result.get("error"));
    }

    @Test void frozenDailyAndWeeklyJobsReportDeferralWithoutReadsWritesOrAttemptStamps() throws Exception {
        var daily = new DailyCloseJob(db, broker, config, "alpaca");
        var weekly = new WeeklyValidationJob(db, config, "alpaca");
        try (var lease = AlpacaClient.MUTATIONS.tryFreeze(Duration.ZERO).orElseThrow()) {
            assertDeferred(daily.runFor(DATE));
            assertDeferred(weekly.runNow());
            verifyNoInteractions(db, broker, config);
        }
    }

    @Test void admittedDailyJobScopesCorrectionsAndDigestCompletion() throws Exception {
        Instant entry = Instant.parse("2026-12-04T16:00:00Z");
        Instant exit = entry.plusSeconds(3600);
        var original = new TradeDatabase.TradeRow(1, "SPY", "MACD", entry, exit, 100, 101, 1, 1,
                null, null);
        var corrected = new TradeDatabase.TradeRow(1, "SPY", "MACD", entry, exit, 100.1, 100.9, 1, .8,
                null, null);
        when(db.getClosedTradesBetween(eq("alpaca"), any(), any())).thenReturn(List.of(original), List.of(corrected));
        when(db.getBlockedEntries(2, 5000)).thenReturn(List.of());
        when(broker.getOrderHistory(null, 500)).thenReturn(JSON.readTree(
                "[{\"symbol\":\"SPY\",\"side\":\"buy\",\"filled_qty\":\"1\",\"filled_avg_price\":\"100.1\",\"filled_at\":\"" + entry + "\"},"
                        + "{\"symbol\":\"SPY\",\"side\":\"sell\",\"filled_qty\":\"1\",\"filled_avg_price\":\"100.9\",\"filled_at\":\"" + exit + "\"}]"));
        when(broker.getMarketCalendar(DATE)).thenReturn(JSON.readTree("[]"));
        doAnswer(call -> { assertAdmitted(); return null; })
                .when(db).updateTradeFills(eq(1), anyDouble(), anyDouble(), anyDouble());
        doAnswer(call -> { assertAdmitted(); return null; })
                .when(db).saveBotState(anyString(), anyString());

        var result = new DailyCloseJob(db, broker, config, "alpaca").runFor(DATE);
        assertFalse(result.containsKey("error"), "admitted digest should finish successfully");
        assertEquals(1, result.get("trades"));
        verify(db).updateTradeFills(eq(1), anyDouble(), anyDouble(), anyDouble());
        verify(db).saveBotState(eq("digest:" + DATE), anyString());
        verify(db).saveBotState(eq("digest_done:" + DATE), anyString());
        try (var lease = AlpacaClient.MUTATIONS.tryFreeze(Duration.ZERO).orElseThrow()) {
            assertTrue(AlpacaClient.MUTATIONS.admissionClosed());
        }
    }

    @Test void admittedFailedWeeklyRunStampsAttemptUnderScopeThenReleasesIt() throws Exception {
        // Fail before a real Alpaca client could be constructed.
        when(config.getMainBullishSymbols()).thenThrow(new IllegalStateException("synthetic input failure"));
        doAnswer(call -> { assertAdmitted(); return null; })
                .when(db).saveBotState(eq("weekly_validation_last_run"), anyString());

        var result = new WeeklyValidationJob(db, config, "alpaca").runNow();
        assertEquals("synthetic input failure", result.get("error"));
        verify(db).saveBotState(eq("weekly_validation_last_run"), anyString());
        verifyNoMoreInteractions(db);
        verifyNoInteractions(broker);
        try (var lease = AlpacaClient.MUTATIONS.tryFreeze(Duration.ZERO).orElseThrow()) {
            assertTrue(AlpacaClient.MUTATIONS.admissionClosed());
        }
    }
}

