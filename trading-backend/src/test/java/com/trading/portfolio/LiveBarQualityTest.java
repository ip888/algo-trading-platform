package com.trading.portfolio;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import com.trading.persistence.TradeDatabase;
import com.trading.api.BrokerClient;
import com.trading.strategy.StrategyManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.trading.api.model.LiveBarQuality.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LiveBarQualityTest extends ProfileManagerTestBase {
    private static Bar at(Instant timestamp) {
        return new Bar(timestamp, 10, 10, 10, 10, 1);
    }

    @Test void inclusiveBoundaryAndInvalidInputs() {
        Instant now = Instant.parse("2026-12-14T15:05:03Z");
        assertEquals(FRESH, assess(at(now), now));
        assertEquals(FRESH, assess(at(now.minusSeconds(300)), now));
        assertEquals(STALE, assess(at(now.minusSeconds(300).minusNanos(1)), now));
        assertEquals(FUTURE, assess(at(now.plusNanos(1)), now));
        assertEquals(NO_TIMESTAMP, assess(at(null), now));
        assertEquals(MISSING, assess(null, now));
        assertEquals(INVALID_PRICE, assess(atPrice(now, Double.NaN), now));
        assertEquals(INVALID_PRICE, assess(atPrice(now, Double.POSITIVE_INFINITY), now));
    }

    private static Bar atPrice(Instant time, double price) {
        return new Bar(time, 10, 10, 10, price, 1);
    }

    @Test void bothScansSkipInvalidBarsBeforeStrategyAndResumeOnFreshData() throws Exception {
        setUpCommon();
        when(mockConfig.getSymbolBlacklist()).thenReturn(Set.of());
        when(mockConfig.getScalpSymbols()).thenReturn(List.of("AMD"));
        when(mockConfig.getMaxPositionsAtOnce()).thenReturn(4);
        var data = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(data.getMarketHistory("AMD", 100)).thenReturn(List.of());
        setField("strategyManager", new StrategyManager(data));
        clearInvocations(data);
        var main = ProfileManager.class.getDeclaredMethod("tradeSymbol", String.class, List.class,
            double.class, double.class, MarketRegime.class, double.class, String.class);
        main.setAccessible(true);
        var scalp = ProfileManager.class.getDeclaredMethod("runScalpPriorityScan", Set.class,
            double.class, double.class, MarketRegime.class, double.class, String.class);
        scalp.setAccessible(true);
        for (Bar bad : List.of(at(null), at(Instant.now().plusSeconds(60)), at(Instant.now().minusSeconds(301)))) {
            when(mockClient.getLatestBar("AMD")).thenReturn(Optional.of(bad));
            main.invoke(profileManager, "AMD", List.of("AMD"), 1000, 500, MarketRegime.WEAK_BULL, 15, "[MAIN]");
            scalp.invoke(profileManager, Set.of(), 1000, 500, MarketRegime.WEAK_BULL, 15, "[MAIN]");
        }
        verifyNoInteractions(data);
        assertEquals(6, getField("staleBars"));
        assertEquals(0, getField("evaluatedSymbols"));
        assertEquals(0, getField("symbolErrors"));
        when(mockClient.getLatestBar("AMD")).thenReturn(Optional.of(freshBar(10)));
        main.invoke(profileManager, "AMD", List.of("AMD"), 1000, 500, MarketRegime.WEAK_BULL, 15, "[MAIN]");
        verify(data).getMarketHistory("AMD", 100);
        scalp.invoke(profileManager, Set.of(), 1000, 500, MarketRegime.WEAK_BULL, 15, "[MAIN]");
        assertEquals(2, getField("holdDecisions"));
        assertEquals(6, getField("staleBars"));
    }

    @Test void signalThatExpiredDuringAnalysisCannotStartBuy() throws Exception {
        setUpCommon();
        var buy = ProfileManager.class.getDeclaredMethod("handleBuy", String.class, Bar.class,
            double.class, double.class, double.class, MarketRegime.class, String.class);
        buy.setAccessible(true);
        clearInvocations(mockDatabase, mockClient);
        buy.invoke(profileManager, "AMD", at(Instant.now().minusSeconds(301)), 1000, 500, 15,
            MarketRegime.WEAK_BULL, "[MAIN]");
        assertEquals(1, getField("staleBars"));
        verifyNoInteractions(mockDatabase, mockClient);
    }

    @Test void expiryAfterAdmissionReleasesOnlyTheUnsentIntent(@TempDir Path dir) throws Exception {
        setUpCommon();
        try (var db = new TradeDatabase(dir.resolve("intent.db").toString())) {
            setField("database", db);
            assertTrue(db.claimBrokerEntryIntent("alpaca", "AMD", "expired"));
            assertTrue(db.claimBrokerEntryIntent("alpaca", "QQQ", "valid"));
            assertFalse(profileManager.validateUnsubmittedBuy("AMD", "expired", at(Instant.now().minusSeconds(301))));
            assertNull(db.getBrokerEntryIntent("alpaca", "AMD"));
            assertTrue(profileManager.validateUnsubmittedBuy("QQQ", "valid", freshBar(10)));
            assertNotNull(db.getBrokerEntryIntent("alpaca", "QQQ"));
        }
    }

    @Test void staleAndMissingQuotesCanRecoverOncePerSymbolWithinCycleBudget() throws Exception {
        setUpCommon();
        Instant minute = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MINUTES).minusSeconds(60);
        var stale = at(minute.minusSeconds(600));
        var recent = at(minute);
        when(mockClient.getLatestBar("A")).thenReturn(Optional.of(stale));
        when(mockClient.getLatestBar("B")).thenReturn(Optional.empty());
        when(mockClient.getLatestBar("C")).thenReturn(Optional.of(stale));
        when(mockClient.getBars("A", "1Min", 1)).thenReturn(List.of(recent));
        when(mockClient.getBars("B", "1Min", 1)).thenReturn(List.of(recent));
        assertSame(stale, profileManager.scanBar("A", true).orElseThrow());
        assertSame(recent, profileManager.scanBar("A", false).orElseThrow());
        assertSame(recent, profileManager.scanBar("B", false).orElseThrow());
        assertSame(stale, profileManager.scanBar("C", false).orElseThrow());
        verify(mockClient, times(2)).getBars(anyString(), eq("1Min"), eq(1));
        assertEquals(List.of("SCAN_MINUTE_RECOVERED", "SCAN_MINUTE_RECOVERED"), getField("reasons"));
    }

    @Test void failedRecoveryAndInvalidInputsRemainRejected() throws Exception {
        setUpCommon();
        var now = Instant.now();
        var future = at(now.plusSeconds(300));
        var stale = at(now.minusSeconds(600));
        when(mockClient.getLatestBar("A")).thenReturn(Optional.of(future)).thenReturn(Optional.of(stale));
        when(mockClient.getBars("A", "1Min", 1)).thenThrow(new IllegalStateException("fixture"));
        assertSame(future, profileManager.scanBar("A", false).orElseThrow());
        assertSame(stale, profileManager.scanBar("A", false).orElseThrow());
        verify(mockClient, times(1)).getBars("A", "1Min", 1);
        var end = now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        assertNotNull(completedMinute(List.of(at(end.minusSeconds(300))), end));
        assertNull(completedMinute(List.of(at(end.minusSeconds(360))), end));
        assertNull(completedMinute(List.of(at(end.minusSeconds(61))), end));
        assertNull(completedMinute(List.of(at(end)), end));
        assertNull(completedMinute(List.of(at(end.minusSeconds(60)), at(end.minusSeconds(120))), end));
        assertNull(completedMinute(List.of(new Bar(end.minusSeconds(60), 5, 6, 4, 7, 2)), end));
        assertNull(completedMinute(List.of(new Bar(end.minusSeconds(60), 5, 6, 4, 5, 0)), end));
    }
}
