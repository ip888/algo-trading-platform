package com.trading.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.api.ResilientBrokerClient;
import com.trading.api.model.Position;
import com.trading.config.Config;
import com.trading.exits.ExitStrategyManager;
import com.trading.persistence.TradeDatabase;
import com.trading.strategy.TradingProfile;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Shared scaffolding for ProfileManager unit tests.
 * Uses sun.misc.Unsafe to allocate ProfileManager without invoking its constructor
 * (which requires a fully-wired dependency graph).
 *
 * Note: BrokerClient is an interface — mocking it via ByteBuddy fails on Java 25.
 * getDelegate() is left returning null (the SUBCLASS mock's default); calls to it
 * are wrapped in try/catch in production code and degrade gracefully.
 */
abstract class ProfileManagerTestBase {
    static com.trading.api.model.Bar freshBar(double price) {
        return new com.trading.api.model.Bar(java.time.Instant.now(), price, price, price, price, 1_000);
    }


    static final ObjectMapper MAPPER = new ObjectMapper();

    ProfileManager profileManager;
    ResilientBrokerClient mockClient;
    Config mockConfig;
    TradeDatabase mockDatabase;
    PortfolioManager portfolio;

    // ── Reflection helpers ──────────────────────────────────────────────────

    static ProfileManager allocate() throws Exception {
        var unsafeClass = Class.forName("sun.misc.Unsafe");
        var f = unsafeClass.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        var unsafe = f.get(null);
        var m = unsafeClass.getMethod("allocateInstance", Class.class);
        return (ProfileManager) m.invoke(unsafe, ProfileManager.class);
    }

    void setField(String name, Object value) throws Exception {
        Field f = ProfileManager.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(profileManager, value);
    }

    Object getField(String name) throws Exception {
        Field f = ProfileManager.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(profileManager);
    }

    void invokeRiskExits() throws Exception {
        // checkAllPositionsForRiskExits lives on ExitEvaluator since 2026-08-30 — see its class Javadoc.
        Method m = ExitEvaluator.class.getDeclaredMethod("checkAllPositionsForRiskExits", String.class);
        m.setAccessible(true);
        m.invoke(getField("exitEvaluator"), "[MAIN]");
    }

    // ── Common fixtures ─────────────────────────────────────────────────────

    TradingProfile mainProfile() {
        return new TradingProfile(
            "MAIN", true, 0.60, 3.0, 1.5, 0.7,
            List.of("SPY", "QQQ", "AAPL"), List.of("SH", "PSQ"),
            20.0, 2.0, "MACD",
            Duration.ofHours(4), Duration.ofDays(5)
        );
    }

    ResilientBrokerClient mockClient() {
        // SUBCLASS mock maker works on Java 25; the default ByteBuddy-based maker does not.
        // getDelegate() returns null by default — callers wrap it in try/catch.
        return mock(ResilientBrokerClient.class, withSettings()
            .mockMaker(org.mockito.MockMakers.SUBCLASS)
            .defaultAnswer(inv -> {
                Class<?> rt = inv.getMethod().getReturnType();
                if (rt == void.class) return null;
                if (rt == List.class) return List.of();
                if (rt == Optional.class) return Optional.empty();
                return null;
            }));
    }

    Config mockConfig() {
        var cfg = mock(Config.class, withSettings()
            .mockMaker(org.mockito.MockMakers.SUBCLASS)
            .defaultAnswer(inv -> {
                Class<?> rt = inv.getMethod().getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                if (rt == double.class) return 0.0;
                return null;
            }));
        when(cfg.isMaxLossExitEnabled()).thenReturn(true);
        when(cfg.getMaxLossPercent()).thenReturn(2.5);
        when(cfg.getMaxHoldTimeHours()).thenReturn(48);
        when(cfg.isPreEarningsExitEnabled()).thenReturn(false);
        when(cfg.isTrailingTargetsEnabled()).thenReturn(false);
        when(cfg.isTimeDecayExits()).thenReturn(false);
        when(cfg.isMomentumAccelerationExits()).thenReturn(false);
        when(cfg.isPositionHealthScoring()).thenReturn(false);
        when(cfg.getStopLossCooldownMs()).thenReturn(0L);
        // Prevent the absolute-hold-cap from firing (default 0L causes every position to exit
        // immediately because holdTime.toHours() >= 0 is always true).
        when(cfg.getMaxAbsoluteHoldHours()).thenReturn(240); // 10 days
        return cfg;
    }

    /** Helper: a broker-side position. currentPrice derived from marketValue. */
    Position brokerPos(String symbol, double qty, double entryPrice, double currentPrice) {
        return new Position(symbol, qty, currentPrice * qty, entryPrice, (currentPrice - entryPrice) * qty);
    }

    void setUpCommon() throws Exception {
        profileManager = allocate();
        mockClient  = mockClient();
        mockConfig  = mockConfig();
        mockDatabase = mock(TradeDatabase.class, withSettings()
            .mockMaker(org.mockito.MockMakers.SUBCLASS));

        portfolio = new PortfolioManager(List.of("SPY", "QQQ", "AAPL", "NVDA"), 100_000.0);

        when(mockDatabase.getOpenTradeRecords(anyString())).thenReturn(List.of());
        when(mockDatabase.wasRecentlyClosed(anyString(), anyString(), anyLong())).thenReturn(false);
        when(mockClient.getOpenOrders(anyString())).thenReturn(MAPPER.createArrayNode());
        when(mockClient.getOrderHistory(anyString(), anyInt())).thenReturn(MAPPER.createArrayNode());
        doNothing().when(mockClient).placeNativeStopOrder(anyString(), anyDouble(), anyDouble());

        var profile = mainProfile();
        var exitStrategyManager = new ExitStrategyManager(mockConfig);
        var phase2ExitStrategies = new com.trading.exits.Phase2ExitStrategies(mockConfig);
        var trailingTargetManager = new com.trading.exits.TrailingTargetManager(mockConfig);
        var orderTypeSelector = new com.trading.execution.SmartOrderTypeSelector();
        // timeDecayExitManager is a final instance field set in constructor — null after allocateInstance.
        // checkAllPositionsForRiskExits calls timeDecayExitManager.shouldExit() for all tracked positions;
        // without this, it NPEs silently (caught by the outer try/catch) and regime exits never run.
        var timeDecayExitManager = new com.trading.exits.TimeDecayExitManager(mockConfig);
        // riskGate is a final field with inline init (`= new RiskGate()`) — bypassed by
        // allocateInstance(). Its own no-arg constructor runs normally once we build one here
        // (it's ProfileManager's constructor that's bypassed, not RiskGate's), so all of
        // RiskGate's internal maps/defaults come out correctly initialized — no per-field
        // seeding needed, just this one line.
        var riskGate = new RiskGate();

        setField("profile", profile);
        setField("capital", 10_000.0);
        setField("client", mockClient);
        setField("config", mockConfig);
        setField("database", mockDatabase);
        setField("portfolio", portfolio);
        setField("reportedNonLongPositions", new java.util.HashSet<String>());
        setField("reportedRecoveryRiskConflicts", new java.util.HashSet<String>());
        setField("exitStrategyManager", exitStrategyManager);
        setField("phase2ExitStrategies", phase2ExitStrategies);
        setField("trailingTargetManager", trailingTargetManager);
        setField("orderTypeSelector", orderTypeSelector);
        setField("latestVix", 15.0);
        setField("latestEquity", 10_000.0);
        setField("running", true);
        setField("brokerName", "alpaca");
        setField("latestRegime", com.trading.analysis.MarketRegimeDetector.MarketRegime.RANGE_BOUND);
        setField("todayPnL", 0.0);
        // PDTProtection is used in handleBuy; allocate a real (disabled) instance so it doesn't NPE.
        setField("pdtProtection",
            new com.trading.protection.PDTProtection(mockDatabase, false, "alpaca"));
        // MarketBreadthAnalyzer is used in handleBuy Phase 3; instantiate with mockConfig
        // (isMarketBreadthFilter() returns false → isMarketHealthy() always returns true).
        setField("marketBreadthAnalyzer",
            new com.trading.analysis.MarketBreadthAnalyzer(mockConfig));
        setField("timeDecayExitManager", timeDecayExitManager);
        setField("riskGate", riskGate);

        // exitEvaluator is a final field with inline init — bypassed by allocateInstance(), same
        // as riskGate above. Built manually here from the same collaborators just seeded so its
        // behavior matches what ProfileManager's real constructor would have wired. The
        // latestVix/latestRegime/latestEquity suppliers reflect into profileManager's own fields
        // at call time (not a snapshot taken now) so a test that later does
        // setField("latestRegime", ...) is still seen by ExitEvaluator, exactly like the real
        // constructor's suppliers reading the live volatile fields.
        java.util.function.DoubleSupplier vixSupplier = () -> {
            try { return (double) getField("latestVix"); } catch (Exception e) { throw new RuntimeException(e); }
        };
        java.util.function.Supplier<com.trading.analysis.MarketRegimeDetector.MarketRegime> regimeSupplier = () -> {
            try {
                return (com.trading.analysis.MarketRegimeDetector.MarketRegime) getField("latestRegime");
            } catch (Exception e) { throw new RuntimeException(e); }
        };
        java.util.function.DoubleSupplier equitySupplier = () -> {
            try { return (double) getField("latestEquity"); } catch (Exception e) { throw new RuntimeException(e); }
        };
        java.util.function.BiConsumer<String, Double> updateDailyPnLFn = (prefix, pnl) -> {
            try {
                Method m = ProfileManager.class.getDeclaredMethod("updateDailyPnL", String.class, double.class);
                m.setAccessible(true);
                m.invoke(profileManager, prefix, pnl);
            } catch (Exception e) { throw new RuntimeException(e); }
        };
        var exitEvaluator = new ExitEvaluator(profile, "alpaca", mockConfig, mockDatabase, mockClient,
            portfolio, riskGate, exitStrategyManager, phase2ExitStrategies, timeDecayExitManager,
            trailingTargetManager, orderTypeSelector, null, null, 10_000.0,
            vixSupplier, regimeSupplier, equitySupplier, updateDailyPnLFn);
        setField("exitEvaluator", exitEvaluator);

        // entryEvaluator is a final field with inline init — bypassed by allocateInstance(), same
        // as exitEvaluator above. marketHoursFilter/correlationCalculator/sentimentAnalyzer/
        // signalPredictor/mlEntryScorer/volumeProfileAnalyzer aren't seeded on profileManager by
        // this base setup, so they stay null here too — every gate that would touch them is
        // guarded by a config flag that defaults false via mockConfig()'s defaultAnswer, or (for
        // volume profile) by the default RANGE_BOUND test regime, so the gates are never reached.
        java.util.function.DoubleSupplier todayPnLSupplier = () -> {
            try { return (double) getField("todayPnL"); } catch (Exception e) { throw new RuntimeException(e); }
        };
        java.util.function.Supplier<java.time.Instant> bearishRegimeMarketStartSupplier = () -> {
            try { return (java.time.Instant) getField("bearishRegimeMarketStart"); } catch (Exception e) { throw new RuntimeException(e); }
        };
        var entryEvaluator = new EntryEvaluator(profile, mockConfig, mockDatabase, mockClient, portfolio,
            riskGate, (com.trading.protection.PDTProtection) getField("pdtProtection"), null, null, null, null,
            (com.trading.analysis.MarketBreadthAnalyzer) getField("marketBreadthAnalyzer"), null, null,
            todayPnLSupplier, bearishRegimeMarketStartSupplier);
        setField("entryEvaluator", entryEvaluator);
    }
}
