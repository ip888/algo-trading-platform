package com.trading.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.api.ResilientAlpacaClient;
import com.trading.api.ResilientBrokerClient;
import com.trading.api.model.Position;
import com.trading.config.Config;
import com.trading.persistence.TradeDatabase;
import com.trading.strategy.TradingProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for EOD exit correctness.
 *
 * Covers:
 * - EOD exit fires once per day (past-threshold, not narrow window)
 * - EOD exit only cancels STOP orders — never pending sell orders
 * - EOD exit writes database.closeTrade() immediately (no re-entry window)
 * - EOD exit retries if positions remain after first attempt
 * - isGoodEntryTime() blocks entries at/after EOD time regardless of isAvoidFirst15Minutes
 * - isGoodEntryTime() blocks entries even when isAvoidFirst15Minutes=false (the dead-code bug)
 */
@DisplayName("ProfileManager EOD Exit Tests")
class ProfileManagerEodExitTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ProfileManager profileManager;
    private ResilientAlpacaClient mockClient;
    private Config mockConfig;
    private TradeDatabase mockDatabase;
    private PortfolioManager portfolio;

    // ===================== Harness =====================

    @SuppressWarnings("removal")
    private static ProfileManager allocateProfileManager() throws Exception {
        var unsafeClass = Class.forName("sun.misc.Unsafe");
        var unsafeField = unsafeClass.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        var unsafe = unsafeField.get(null);
        var allocateMethod = unsafeClass.getMethod("allocateInstance", Class.class);
        return (ProfileManager) allocateMethod.invoke(unsafe, ProfileManager.class);
    }

    private void setField(String name, Object value) throws Exception {
        Field f = ProfileManager.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(profileManager, value);
    }

    private <T> T getField(String name) throws Exception {
        Field f = ProfileManager.class.getDeclaredField(name);
        f.setAccessible(true);
        @SuppressWarnings("unchecked") T v = (T) f.get(profileManager);
        return v;
    }

    private Object invokePrivate(String name, Class<?>[] types, Object... args) throws Exception {
        Method m = ProfileManager.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(profileManager, args);
    }

    /**
     * checkAndExecuteEodExit lives on ExitEvaluator since 2026-08-30 (see its class Javadoc) —
     * invoke on the exitEvaluator instance held by profileManager instead of on ProfileManager.
     */
    private Object invokeOnExitEvaluator(String name, Class<?>[] types, Object... args) throws Exception {
        Method m = ExitEvaluator.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(getField("exitEvaluator"), args);
    }

    /** eodExitExecutedDate lives on ExitEvaluator since 2026-08-30 — reflect through it. */
    private <T> T getExitEvaluatorField(String name) throws Exception {
        Field f = ExitEvaluator.class.getDeclaredField(name);
        f.setAccessible(true);
        @SuppressWarnings("unchecked") T v = (T) f.get(getField("exitEvaluator"));
        return v;
    }

    private ResilientAlpacaClient createMockClient() {
        return mock(ResilientAlpacaClient.class, withSettings()
                .mockMaker(org.mockito.MockMakers.SUBCLASS)
                .defaultAnswer(inv -> {
                    if (inv.getMethod().getReturnType() == void.class) return null;
                    if (inv.getMethod().getReturnType() == List.class) return List.of();
                    if (inv.getMethod().getReturnType() == Optional.class) return Optional.empty();
                    return null;
                }));
    }

    private Config createMockConfig(String eodTime) {
        Config cfg = mock(Config.class, withSettings()
                .mockMaker(org.mockito.MockMakers.SUBCLASS)
                .defaultAnswer(inv -> {
                    Class<?> rt = inv.getMethod().getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class) return 0;
                    if (rt == long.class) return 0L;
                    if (rt == double.class) return 0.0;
                    if (rt == String.class) return "";
                    if (rt == List.class) return List.of();
                    return null;
                }));
        when(cfg.isEodExitEnabled()).thenReturn(true);
        when(cfg.getEodExitTime()).thenReturn(eodTime);
        when(cfg.isAvoidFirst15Minutes()).thenReturn(false);
        when(cfg.isAvoidLast30Minutes()).thenReturn(false);
        when(cfg.getMaxPositionsAtOnce()).thenReturn(5);
        when(cfg.isMaxLossExitEnabled()).thenReturn(false);
        when(cfg.getStopLossCooldownMs()).thenReturn(1800000L);
        when(cfg.isBreakevenStopEnabled()).thenReturn(false);
        when(cfg.getSmartCapitalReservePercent()).thenReturn(0.10);
        when(cfg.getTradingMode()).thenReturn("LIVE");
        return cfg;
    }

    private TradingProfile createMainProfile() {
        return new TradingProfile("MAIN", true, 0.60, 1.5, 0.8, 0.7,
                List.of("SPY", "QQQ"), List.of("SH"), 20.0, 2.0,
                "MACD", Duration.ofDays(2), Duration.ofDays(7));
    }

    /** Build a single-element ArrayNode representing an open stop sell order. */
    private ArrayNode stopSellOrder(String id) {
        ArrayNode arr = MAPPER.createArrayNode();
        ObjectNode o = MAPPER.createObjectNode();
        o.put("id", id);
        o.put("type", "stop");
        o.put("side", "sell");
        arr.add(o);
        return arr;
    }

    /** Build a single-element ArrayNode representing an open market sell order (pending fill). */
    private ArrayNode marketSellOrder(String id) {
        ArrayNode arr = MAPPER.createArrayNode();
        ObjectNode o = MAPPER.createObjectNode();
        o.put("id", id);
        o.put("type", "market");
        o.put("side", "sell");
        arr.add(o);
        return arr;
    }

    private ArrayNode emptyOrders() {
        return MAPPER.createArrayNode();
    }

    /** One AAPL position: 2 shares at $300 entry, $300 market value = $600 value ($300/share). */
    private Position aaplPosition() {
        return new Position("AAPL", 2.0, 600.0, 300.0, 0.0);
    }

    @BeforeEach
    void setUp() throws Exception {
        profileManager = allocateProfileManager();

        mockClient = createMockClient();
        mockConfig = createMockConfig("15:30");
        mockDatabase = mock(TradeDatabase.class, withSettings()
                .mockMaker(org.mockito.MockMakers.SUBCLASS));

        portfolio = new PortfolioManager(List.of("AAPL", "QQQ"), 100_000.0);

        var profile = createMainProfile();
        var phase2ExitStrategies = new com.trading.exits.Phase2ExitStrategies(mockConfig);
        var trailingTargetManager = new com.trading.exits.TrailingTargetManager(mockConfig);
        var orderTypeSelector = new com.trading.execution.SmartOrderTypeSelector();
        var exitStrategyManager = new com.trading.exits.ExitStrategyManager(mockConfig);
        // timeDecayExitManager is a final field initialized in constructor — null after allocateInstance.
        var timeDecayExitManager = new com.trading.exits.TimeDecayExitManager(mockConfig);
        // riskGate is a final field with inline init (`= new RiskGate()`) — bypassed by
        // allocateInstance(). Its own no-arg constructor runs normally once we build one here, so
        // its internal maps/defaults come out correctly initialized — no per-field seeding needed.
        var riskGate = new RiskGate();

        setField("profile", profile);
        setField("capital", 100_000.0);
        setField("client", mockClient);
        setField("config", mockConfig);
        setField("database", mockDatabase);
        setField("portfolio", portfolio);
        setField("brokerName", "alpaca");
        setField("latestVix", 15.0);
        setField("latestEquity", 100_000.0);
        setField("running", true);

        // Phase2 + trailing exits needed by other PM methods
        setField("phase2ExitStrategies", phase2ExitStrategies);
        setField("trailingTargetManager", trailingTargetManager);
        setField("orderTypeSelector", orderTypeSelector);
        setField("exitStrategyManager", exitStrategyManager);
        setField("latestRegime", com.trading.analysis.MarketRegimeDetector.MarketRegime.RANGE_BOUND);
        setField("timeDecayExitManager", timeDecayExitManager);
        setField("riskGate", riskGate);
        setField("todayPnL", 0.0);

        buildExitEvaluator(profile);
    }

    /**
     * (Re)builds exitEvaluator from whatever is currently on profileManager plus the given
     * profile, and sets it via reflection. profile is a plain constructor-injected field on
     * ExitEvaluator (matching production, where it's immutable after construction) — so a test
     * that swaps profileManager's profile via setField (e.g. eodExitSkipsForExperimentalProfile)
     * must call this again afterwards, or the already-built exitEvaluator keeps seeing the old one.
     */
    private void buildExitEvaluator(TradingProfile profile) throws Exception {
        // exitEvaluator is a final field with inline init — bypassed by allocateInstance(), same
        // as riskGate. Built manually from whatever is currently seeded on profileManager.
        // Constructing it normally (not via Unsafe) means its own field initializers — including
        // breakevenStopsActive and eodExitExecutedDate=null — run correctly.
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
            (PortfolioManager) getField("portfolio"), (RiskGate) getField("riskGate"),
            (com.trading.exits.ExitStrategyManager) getField("exitStrategyManager"),
            (com.trading.exits.Phase2ExitStrategies) getField("phase2ExitStrategies"),
            (com.trading.exits.TimeDecayExitManager) getField("timeDecayExitManager"),
            (com.trading.exits.TrailingTargetManager) getField("trailingTargetManager"),
            (com.trading.execution.SmartOrderTypeSelector) getField("orderTypeSelector"),
            null, null, 100_000.0,
            vixSupplier, regimeSupplier, equitySupplier, updateDailyPnLFn);
        setField("exitEvaluator", exitEvaluator);
    }

    // ===================== Tests: isGoodEntryTime EOD block =====================

    @Test
    @DisplayName("isGoodEntryTime blocks entries at EOD time even when isAvoidFirst15Minutes=false")
    void entryBlockedAtEodTime_regardlessOfAvoidFirst15Flag() throws Exception {
        // The old bug: EOD block was inside isAvoidFirst15Minutes guard which defaults false.
        // With the fix, EOD block is always evaluated first.
        when(mockConfig.isEodExitEnabled()).thenReturn(true);
        when(mockConfig.getEodExitTime()).thenReturn("00:00"); // midnight = always past in ET
        when(mockConfig.isAvoidFirst15Minutes()).thenReturn(false);

        Boolean result = (Boolean) invokePrivate("isGoodEntryTime", new Class[]{});

        assertFalse(result, "Entry must be blocked at/after EOD time regardless of isAvoidFirst15Minutes");
    }

    @Test
    @DisplayName("isGoodEntryTime allows entries well before EOD time")
    void entryAllowedBeforeEodTime() throws Exception {
        when(mockConfig.isEodExitEnabled()).thenReturn(true);
        when(mockConfig.getEodExitTime()).thenReturn("23:59"); // far future
        when(mockConfig.isAvoidFirst15Minutes()).thenReturn(false);

        Boolean result = (Boolean) invokePrivate("isGoodEntryTime", new Class[]{});

        assertTrue(result, "Entry must be allowed well before EOD time");
    }

    @Test
    @DisplayName("isGoodEntryTime allows entries when EOD exit is disabled")
    void entryAllowedWhenEodExitDisabled() throws Exception {
        when(mockConfig.isEodExitEnabled()).thenReturn(false);
        when(mockConfig.isAvoidFirst15Minutes()).thenReturn(false);

        Boolean result = (Boolean) invokePrivate("isGoodEntryTime", new Class[]{});

        assertTrue(result, "Entry must be allowed when EOD exit feature is off");
    }

    // ===================== Tests: checkAndExecuteEodExit =====================

    @Test
    @DisplayName("EOD exit fires and sells all positions when time is past 15:30")
    void eodExitFiresWhenTimePassed() throws Exception {
        when(mockConfig.getEodExitTime()).thenReturn("00:00"); // always past
        when(mockClient.getPositions())
                .thenReturn(List.of(aaplPosition()))   // first call: positions present
                .thenReturn(List.of());                // second call: verify closure
        when(mockClient.getOpenOrders("AAPL")).thenReturn(emptyOrders());

        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");

        verify(mockClient).placeOrder("AAPL", 2.0, "sell", "market", "day", null);
    }

    @Test
    @DisplayName("EOD exit does NOT fire before 15:30")
    void eodExitDoesNotFireBeforeTime() throws Exception {
        when(mockConfig.getEodExitTime()).thenReturn("23:59"); // far future

        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");

        verify(mockClient, never()).placeOrder(any(), anyDouble(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("EOD exit only fires once per day — once-per-day guard prevents duplicate sells")
    void eodExitOnlyFiresOncePerDay() throws Exception {
        when(mockConfig.getEodExitTime()).thenReturn("00:00");
        when(mockClient.getPositions()).thenReturn(List.of());

        // First invocation — fires, marks date
        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");
        // Second invocation same day — must be skipped
        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");

        // getPositions should be called only once (first invocation)
        verify(mockClient, times(1)).getPositions();
    }

    @Test
    void regularEodDoesNotSubmitAfterVerifiedClose() throws Exception {
        var date = LocalDate.now();
        var outcome = invokeOnExitEvaluator("checkAndExecuteEodExit",
                new Class[]{String.class, LocalDate.class, java.time.Instant.class},
                "[MAIN]", date, java.time.Instant.now().minusSeconds(1));
        assertEquals("EOD_UNKNOWN", outcome);
        verify(mockClient, never()).getPositions();
        verify(mockClient, never()).placeOrder(any(), anyDouble(), any(), any(), any(), any());
    }

    @Test
    void regularEodRechecksLatePositionAfterEarlierFlatConfirmation() throws Exception {
        var date = LocalDate.now();
        var deadline = java.time.Instant.now().plusSeconds(120);
        when(mockClient.getPositions()).thenReturn(List.of(), List.of(aaplPosition()), List.of());
        when(mockClient.getOpenOrders("AAPL")).thenReturn(emptyOrders());
        var signature = new Class[]{String.class, LocalDate.class, java.time.Instant.class};
        assertEquals("EOD_COMPLETE", invokeOnExitEvaluator("checkAndExecuteEodExit",
                signature, "[MAIN]", date, deadline));
        assertEquals("EOD_COMPLETE", invokeOnExitEvaluator("checkAndExecuteEodExit",
                signature, "[MAIN]", date, deadline));
        verify(mockClient).placeOrder("AAPL", 2.0, "sell", "market", "day", null);
    }

    private TradeDatabase.UrgentRetryOwner stubOwnedEod() {
        when(mockClient.beginMutationScope()).thenReturn(() -> {});
        var owner = new TradeDatabase.UrgentRetryOwner(1, "entry", 2, Instant.now().minusSeconds(100));
        when(mockDatabase.captureUrgentRetryOwner("alpaca", "AAPL", 2.0)).thenReturn(owner);
        when(mockDatabase.hasOpenUrgentRetryOwner("alpaca", "AAPL", owner)).thenReturn(true);
        return owner;
    }

    @Test
    void regularEodDurableFillPriceIsReadOnceAndPersistedBeforeCompletion() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(List.of(aaplPosition()), List.of(aaplPosition()), List.of());
        when(mockClient.getOpenOrders("AAPL")).thenReturn(emptyOrders());
        when(mockClient.getOpenOrders(isNull())).thenReturn(emptyOrders());
        var owner = stubOwnedEod();
        var fill = new ResilientBrokerClient.OwnedUrgentSellFill("sell", 301.0, Instant.now().minusSeconds(1));
        when(mockClient.placeOwnedEodSellBefore(eq("AAPL"), eq(2.0), any(), eq(owner))).thenReturn(fill);
        when(mockDatabase.closeOwnedEodExit("alpaca", "AAPL", "sell", owner, fill.filledAt(), fill.price())).thenReturn(true);
        when(mockDatabase.unresolvedUrgentExits("alpaca")).thenReturn(List.of());

        var outcome = invokeOnExitEvaluator("checkAndExecuteEodExit",
                new Class[]{String.class, LocalDate.class, java.time.Instant.class},
                "[MAIN]", LocalDate.now(), java.time.Instant.now().plusSeconds(120));

        assertEquals("EOD_COMPLETE", outcome);
        verify(mockClient).placeOwnedEodSellBefore(eq("AAPL"), eq(2.0), any(), eq(owner));
        verify(mockClient, never()).getConfirmedSellFillPrice(anyString());
        verify(mockDatabase).closeOwnedEodExit("alpaca", "AAPL", "sell", owner, fill.filledAt(), fill.price());
        verify(mockDatabase, never()).closeTrade(anyString(), any(), anyDouble(), anyDouble(), anyString(), anyString());
    }

    @Test
    void regularEodAccountingFailureRetainsLocalPositionForReconciliation() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(List.of(aaplPosition()), List.of(aaplPosition()), List.of());
        when(mockClient.getOpenOrders("AAPL")).thenReturn(emptyOrders());
        when(mockClient.getOpenOrders(isNull())).thenReturn(emptyOrders());
        var owner = stubOwnedEod();
        var fill = new ResilientBrokerClient.OwnedUrgentSellFill("sell", 301.0, Instant.now().minusSeconds(1));
        when(mockClient.placeOwnedEodSellBefore(eq("AAPL"), eq(2.0), any(), eq(owner))).thenReturn(fill);
        when(mockDatabase.unresolvedUrgentExits("alpaca")).thenReturn(List.of());
        when(mockDatabase.hasUnresolvedBrokerIntents("alpaca")).thenReturn(true);
        when(mockDatabase.closeOwnedEodExit("alpaca", "AAPL", "sell", owner, fill.filledAt(), fill.price())).thenReturn(false);
        var tracked = new com.trading.risk.TradePosition("AAPL", 300.0, 2.0, 290.0, 310.0,
                java.time.Instant.now().minusSeconds(100), 300.0, 0);
        portfolio.setPosition("AAPL", Optional.of(tracked));

        var outcome = invokeOnExitEvaluator("checkAndExecuteEodExit",
                new Class[]{String.class, LocalDate.class, java.time.Instant.class},
                "[MAIN]", LocalDate.now(), java.time.Instant.now().plusSeconds(120));

        assertEquals("EOD_UNRESOLVED", outcome);
        assertEquals(Optional.of(tracked), portfolio.getPosition("AAPL"));
        verify(mockClient).placeOwnedEodSellBefore(eq("AAPL"), eq(2.0), any(), eq(owner));
        verify(mockClient, never()).getConfirmedSellFillPrice(anyString());
        verify(mockDatabase, never()).closeTrade(anyString(), any(), anyDouble(), anyDouble(), anyString(), anyString());
    }

    @Test
    void regularEodRejectsAmbiguousDuplicateMatchingPositions() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        stubOwnedEod();
        when(mockClient.getPositions()).thenReturn(List.of(aaplPosition(), aaplPosition()));
        when(mockClient.getOpenOrders("AAPL")).thenReturn(emptyOrders());

        var outcome = invokeOnExitEvaluator("checkAndExecuteEodExit",
                new Class[]{String.class, LocalDate.class, java.time.Instant.class},
                "[MAIN]", LocalDate.now(), java.time.Instant.now().plusSeconds(120));

        assertEquals("EOD_UNRESOLVED", outcome);
        verify(mockClient, never()).placeEodSellBefore(anyString(), anyDouble(), any());
        verify(mockClient, never()).placeOwnedEodSellBefore(anyString(), anyDouble(), any(), any());
        verify(mockClient, never()).getConfirmedSellFillPrice(anyString());
        verify(mockDatabase, never()).closeTrade(anyString(), any(), anyDouble(), anyDouble(),
                anyString(), anyString());
    }

    @Test
    void regularEodPreservesProtectionAndReportsUnresolvedAfterNativePartialTarget() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.beginMutationScope()).thenReturn(() -> {});
        when(mockClient.getPositions()).thenReturn(List.of(new Position("AAPL", 1, 300, 300, 0)));
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(
                new TradeDatabase.ReconciliationLot(1, "AAPL", java.time.Instant.now().minusSeconds(100),
                        300, 2, 0, "entry", null, "target", 1, 305)));
        when(mockClient.getOpenOrders("AAPL")).thenReturn(MAPPER.readTree("""
                [{"id":"target","type":"limit","symbol":"AAPL","side":"sell","status":"partially_filled",
                   "qty":"2","filled_qty":"1","filled_avg_price":"305","limit_price":"306"},
                 {"id":"stop","type":"stop","symbol":"AAPL","side":"sell","status":"new",
                   "qty":"1","filled_qty":"0","stop_price":"290"}]
                """));
        var tracked = new com.trading.risk.TradePosition("AAPL", 300.0, 2.0, 290.0, 310.0,
                java.time.Instant.now().minusSeconds(100), 300.0, 0);
        portfolio.setPosition("AAPL", Optional.of(tracked));

        var outcome = invokeOnExitEvaluator("checkAndExecuteEodExit",
                new Class[]{String.class, LocalDate.class, java.time.Instant.class},
                "[MAIN]", LocalDate.now(), java.time.Instant.now().plusSeconds(120));

        assertEquals("EOD_UNRESOLVED", outcome);
        assertEquals(Optional.of(tracked), portfolio.getPosition("AAPL"));
        assertNull(getExitEvaluatorField("eodExitExecutedDate"));
        verify(mockDatabase).rememberUrgentExit(eq("alpaca"), eq("AAPL"), anyLong(), anyString());
        verify(mockClient, never()).cancelOrder(anyString());
        verify(mockClient, never()).amendExitLimitBefore(anyString(), anyString(), any(), any());
        verify(mockClient, never()).placeEodSellBefore(anyString(), anyDouble(), any());
        verify(mockClient, never()).placeOwnedEodSellBefore(anyString(), anyDouble(), any(), any());
        verify(mockDatabase, never()).closeTrade(anyString(), any(), anyDouble(), anyDouble(), anyString(), anyString());
    }

    @Test
    void regularEodBrokerFlatButUnresolvedJournalIsNotCompletion() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(List.of());
        when(mockClient.getOpenOrders(isNull())).thenReturn(emptyOrders());
        when(mockDatabase.unresolvedUrgentExits("alpaca")).thenReturn(List.of());
        when(mockDatabase.hasUnresolvedBrokerIntents("alpaca")).thenReturn(true);
        var outcome = invokeOnExitEvaluator("checkAndExecuteEodExit",
                new Class[]{String.class, LocalDate.class, java.time.Instant.class},
                "[MAIN]", LocalDate.now(), java.time.Instant.now().plusSeconds(120));
        assertEquals("EOD_UNRESOLVED", outcome);
        assertNull(getExitEvaluatorField("eodExitExecutedDate"));
        verify(mockClient, never()).placeOrder(any(), anyDouble(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("EOD exit skips on EXPERIMENTAL profile — only MAIN executes it")
    void eodExitSkipsForExperimentalProfile() throws Exception {
        var expProfile = new TradingProfile("EXPERIMENTAL", false, 0.40, 1.5, 0.8, 0.7,
                List.of("SPY"), List.of("SH"), 20.0, 2.0, "MACD",
                Duration.ofDays(2), Duration.ofDays(7));
        setField("profile", expProfile);
        // exitEvaluator captured MAIN's profile at setUp() time (matches production, where
        // profile is immutable after construction) — rebuild it so it sees the swapped profile.
        buildExitEvaluator(expProfile);

        when(mockConfig.getEodExitTime()).thenReturn("00:00");

        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[EXP]");

        verify(mockClient, never()).getPositions();
        verify(mockClient, never()).placeOrder(any(), anyDouble(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("EOD exit cancels STOP orders but does NOT cancel pending market sell orders")
    void eodExitCancelsStopOrdersNotSellOrders() throws Exception {
        when(mockConfig.getEodExitTime()).thenReturn("00:00");
        when(mockClient.getPositions())
                .thenReturn(List.of(aaplPosition()))
                .thenReturn(List.of());

        // Mix of a stop order + a pending market sell (as if a prior cycle already placed it)
        ArrayNode mixedOrders = MAPPER.createArrayNode();
        ObjectNode stopOrder = MAPPER.createObjectNode();
        stopOrder.put("id", "stop-001");
        stopOrder.put("type", "stop");
        stopOrder.put("side", "sell");
        mixedOrders.add(stopOrder);

        ObjectNode pendingSell = MAPPER.createObjectNode();
        pendingSell.put("id", "sell-001");
        pendingSell.put("type", "market");
        pendingSell.put("side", "sell");
        mixedOrders.add(pendingSell);

        when(mockClient.getOpenOrders("AAPL")).thenReturn(mixedOrders);

        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");

        // Stop order must be cancelled
        verify(mockClient).cancelOrder("stop-001");
        // Pending sell must NOT be cancelled (would create self-cancel loop)
        verify(mockClient, never()).cancelOrder("sell-001");
    }

    @Test
    @DisplayName("EOD exit calls database.closeTrade() immediately — no re-entry window")
    void eodExitClosesDbRecordImmediately() throws Exception {
        when(mockConfig.getEodExitTime()).thenReturn("00:00");
        when(mockClient.getPositions())
                .thenReturn(List.of(aaplPosition()))
                .thenReturn(List.of());
        when(mockClient.getOpenOrders("AAPL")).thenReturn(emptyOrders());

        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");

        // DB must be closed right after the sell, not via later orphan cleanup
        verify(mockDatabase).closeTrade(eq("AAPL"), any(), anyDouble(), anyDouble(), eq("alpaca"), anyString());
    }

    @Test
    @DisplayName("EOD exit retries if positions remain after first sell attempt")
    void eodExitRetriesIfPositionsRemain() throws Exception {
        when(mockConfig.getEodExitTime()).thenReturn("00:00");

        // First invocation: sell placed but position still shows (order pending fill)
        when(mockClient.getPositions())
                .thenReturn(List.of(aaplPosition()))  // entering: has position
                .thenReturn(List.of(aaplPosition())); // verify: still open → retry not done

        when(mockClient.getOpenOrders("AAPL")).thenReturn(emptyOrders());

        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");

        // eodExitExecutedDate must NOT be set when positions remain
        LocalDate executedDate = getExitEvaluatorField("eodExitExecutedDate");
        assertNull(executedDate, "eodExitExecutedDate must stay null when positions remain, to allow retry");

        // Second invocation: Alpaca now empty — retry fires and completes
        when(mockClient.getPositions())
                .thenReturn(List.of(aaplPosition()))
                .thenReturn(List.of()); // verify: now empty
        when(mockClient.getOpenOrders("AAPL")).thenReturn(emptyOrders());

        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");

        LocalDate executedDateAfterSuccess = getExitEvaluatorField("eodExitExecutedDate");
        assertNotNull(executedDateAfterSuccess, "eodExitExecutedDate must be set once all positions are confirmed closed");
    }

    @Test
    @DisplayName("EOD exit marks date complete when no positions exist (already flat)")
    void eodExitMarksDateWhenAlreadyFlat() throws Exception {
        when(mockConfig.getEodExitTime()).thenReturn("00:00");
        when(mockClient.getPositions()).thenReturn(List.of()); // already flat

        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");

        LocalDate executedDate = getExitEvaluatorField("eodExitExecutedDate");
        assertNotNull(executedDate, "eodExitExecutedDate must be set even when already flat (no double-check next cycle)");
        verify(mockClient, never()).placeOrder(any(), anyDouble(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("EOD exit closes multiple positions in a single pass")
    void eodExitClosesMultiplePositions() throws Exception {
        when(mockConfig.getEodExitTime()).thenReturn("00:00");

        var qqq = new Position("QQQ", 1.5, 1110.0, 740.0, 0.0);
        when(mockClient.getPositions())
                .thenReturn(List.of(aaplPosition(), qqq))
                .thenReturn(List.of());
        when(mockClient.getOpenOrders(anyString())).thenReturn(emptyOrders());

        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");

        verify(mockClient).placeOrder("AAPL", 2.0, "sell", "market", "day", null);
        verify(mockClient).placeOrder("QQQ", 1.5, "sell", "market", "day", null);
        verify(mockDatabase).closeTrade(eq("AAPL"), any(), anyDouble(), anyDouble(), eq("alpaca"), anyString());
        verify(mockDatabase).closeTrade(eq("QQQ"), any(), anyDouble(), anyDouble(), eq("alpaca"), anyString());
    }

    @Test
    @DisplayName("EOD exit does not submit a sell for a short position")
    void eodExitDoesNotSellShortPosition() throws Exception {
        when(mockConfig.getEodExitTime()).thenReturn("00:00");
        var shortPos = new Position("SQQQ", -3.0, 120.0, 40.0, 0.0); // short = negative qty
        when(mockClient.getPositions())
                .thenReturn(List.of(shortPos))
                .thenReturn(List.of());
        when(mockClient.getOpenOrders("SQQQ")).thenReturn(emptyOrders());

        invokeOnExitEvaluator("checkAndExecuteEodExit", new Class[]{String.class}, "[MAIN]");

        verify(mockClient, never()).placeOrder("SQQQ", 3.0, "sell", "market", "day", null);
    }
}
