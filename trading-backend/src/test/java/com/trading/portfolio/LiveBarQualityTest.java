package com.trading.portfolio;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import com.trading.persistence.TradeDatabase;
import com.trading.strategy.TradingSignal;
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
        var strategy = mock(StrategyManager.class);
        setField("strategyManager", strategy);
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
        verifyNoInteractions(strategy);
        assertEquals(6, getField("staleBars"));
        assertEquals(0, getField("evaluatedSymbols"));
        assertEquals(0, getField("symbolErrors"));
        when(mockClient.getLatestBar("AMD")).thenReturn(Optional.of(freshBar(10)));
        when(strategy.evaluate("AMD", 10, 0, MarketRegime.WEAK_BULL))
            .thenReturn(new TradingSignal.Hold("test"));
        main.invoke(profileManager, "AMD", List.of("AMD"), 1000, 500, MarketRegime.WEAK_BULL, 15, "[MAIN]");
        when(strategy.evaluateScalpOnly("AMD", 10, 0)).thenReturn(new TradingSignal.Hold("test"));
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
}
