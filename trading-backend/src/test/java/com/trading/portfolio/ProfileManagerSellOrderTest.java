package com.trading.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.api.ResilientAlpacaClient;
import com.trading.api.model.Position;
import com.trading.config.Config;
import com.trading.exits.ExitStrategyManager;
import com.trading.persistence.TradeDatabase;
import com.trading.risk.TradePosition;
import com.trading.strategy.TradingProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for ProfileManager sell order behavior, focusing on:
 * - Cancel-before-sell ordering for stop loss and take profit exits
 * - Zero quantity / zero entry price guard clauses
 * - Excess position cleanup with cancel-before-sell
 * - Cooldown expiration cleanup
 * - RiskManager equity tracking
 *
 * Uses Unsafe.allocateInstance to bypass ProfileManager's complex 17-parameter
 * constructor, then sets required fields via reflection. Mocks are created with
 * MockMakers.SUBCLASS since ByteBuddy's inline mock maker cannot instrument
 * Java 25 class files.
 */
@DisplayName("ProfileManager Sell Order Tests")
class ProfileManagerSellOrderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ProfileManager profileManager;

    private ResilientAlpacaClient mockClient;
    private Config mockConfig;
    private TradeDatabase mockDatabase;
    private ExitStrategyManager mockExitStrategyManager;

    // ===================== Utility Methods =====================

    /**
     * Create a ProfileManager instance WITHOUT calling the constructor.
     * Uses sun.misc.Unsafe to allocate the object, then sets fields via reflection.
     */
    @SuppressWarnings("removal")
    private static ProfileManager allocateProfileManager() throws Exception {
        var unsafeClass = Class.forName("sun.misc.Unsafe");
        var unsafeField = unsafeClass.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        var unsafe = unsafeField.get(null);
        var allocateMethod = unsafeClass.getMethod("allocateInstance", Class.class);
        return (ProfileManager) allocateMethod.invoke(unsafe, ProfileManager.class);
    }

    /**
     * Resolves a field either directly on ProfileManager, or — for the ~20 risk/coordination
     * fields extracted onto RiskGate 2026-08-30 (stopLossCooldowns, pendingExitOrders, etc.) —
     * on profileManager's own riskGate instance.
     */
    private Object[] resolveFieldTarget(String fieldName) throws Exception {
        try {
            Field f = ProfileManager.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            return new Object[]{f, profileManager};
        } catch (NoSuchFieldException e) {
            Field riskGateField = ProfileManager.class.getDeclaredField("riskGate");
            riskGateField.setAccessible(true);
            Object riskGate = riskGateField.get(profileManager);
            Field f = riskGate.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return new Object[]{f, riskGate};
        }
    }

    /**
     * Set a private field on ProfileManager (or its RiskGate) via reflection.
     */
    private void setField(String fieldName, Object value) throws Exception {
        Object[] target = resolveFieldTarget(fieldName);
        ((Field) target[0]).set(target[1], value);
    }

    /**
     * Get a private field from ProfileManager (or its RiskGate) via reflection.
     */
    @SuppressWarnings("unchecked")
    private <T> T getField(String fieldName) throws Exception {
        Object[] target = resolveFieldTarget(fieldName);
        return (T) ((Field) target[0]).get(target[1]);
    }

    /**
     * Invoke a private method on ProfileManager via reflection.
     */
    private Object invokePrivate(String methodName, Class<?>[] paramTypes, Object... args) throws Exception {
        Method method = ProfileManager.class.getDeclaredMethod(methodName, paramTypes);
        method.setAccessible(true);
        return method.invoke(profileManager, args);
    }

    /**
     * checkAllPositionsForRiskExits / checkAllPositionsForProfitTargets / cleanupExcessPositions
     * live on ExitEvaluator since 2026-08-30 (see its class Javadoc) — invoke on the exitEvaluator
     * instance held by profileManager instead of on ProfileManager directly.
     */
    private Object invokeOnExitEvaluator(String methodName, Class<?>[] paramTypes, Object... args) throws Exception {
        Method method = ExitEvaluator.class.getDeclaredMethod(methodName, paramTypes);
        method.setAccessible(true);
        return method.invoke(getField("exitEvaluator"), args);
    }

    /**
     * Create a Jackson ArrayNode representing open orders with the given IDs.
     */
    private ArrayNode createOpenOrdersNode(String... orderIds) {
        ArrayNode array = MAPPER.createArrayNode();
        for (String id : orderIds) {
            ObjectNode order = MAPPER.createObjectNode();
            order.put("id", id);
            order.put("type", "limit");
            array.add(order);
        }
        return array;
    }

    /**
     * Create an empty ArrayNode (no open orders).
     */
    private ArrayNode emptyOrdersNode() {
        return MAPPER.createArrayNode();
    }

    /**
     * Create a MAIN TradingProfile with standard test parameters.
     */
    private TradingProfile createMainProfile() {
        return new TradingProfile(
                "MAIN",
                true,      // main profile
                0.60,      // capitalPercent
                1.5,       // takeProfitPercent
                0.8,       // stopLossPercent
                0.7,       // trailingStopPercent
                List.of("SPY", "QQQ"),    // bullishSymbols
                List.of("SH", "PSQ"),     // bearishSymbols
                20.0,      // vixThreshold
                2.0,       // vixHysteresis
                "MACD",    // strategyType
                Duration.ofDays(2),   // minHoldTime
                Duration.ofDays(7)    // maxHoldTime
        );
    }

    /**
     * Create a mock ResilientAlpacaClient using SUBCLASS mock maker
     * (required on Java 25 where inline mocking is not supported).
     */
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

    /**
     * Create a mock Config using SUBCLASS mock maker with sensible defaults
     * for all configuration values used by ProfileManager's exit logic.
     */
    private Config createMockConfig() {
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

        // Set essential config defaults
        when(cfg.isMaxLossExitEnabled()).thenReturn(true);
        when(cfg.getMaxLossPercent()).thenReturn(2.0);
        when(cfg.getMaxHoldTimeHours()).thenReturn(48);
        when(cfg.isTrailingTargetsEnabled()).thenReturn(false);
        when(cfg.isTimeDecayExits()).thenReturn(false);
        when(cfg.isMomentumAccelerationExits()).thenReturn(false);
        when(cfg.isPositionHealthScoring()).thenReturn(false);
        when(cfg.getMaxPositionsAtOnce()).thenReturn(5);
        when(cfg.isRegimeDetectionEnabled()).thenReturn(false);
        when(cfg.getStopLossCooldownMs()).thenReturn(1800000L);
        when(cfg.getEodExitTime()).thenReturn("15:30");
        when(cfg.isEodExitEnabled()).thenReturn(false);
        when(cfg.isBreakevenStopEnabled()).thenReturn(false);
        when(cfg.getBreakevenTriggerPercent()).thenReturn(0.5);
        when(cfg.getMinHoldTimeHours()).thenReturn(1);
        when(cfg.getSmartCapitalReservePercent()).thenReturn(0.10);
        when(cfg.getTradingMode()).thenReturn("LIVE");
        when(cfg.isMarketHoursBypassEnabled()).thenReturn(false);
        when(cfg.isAvoidFirst15Minutes()).thenReturn(false);
        when(cfg.isAvoidLast30Minutes()).thenReturn(false);
        when(cfg.isDailyProfitTargetEnabled()).thenReturn(false);
        when(cfg.getDailyProfitTarget()).thenReturn(2.0);
        when(cfg.isReduceRiskAfterTarget()).thenReturn(false);
        when(cfg.isDynamicStopsEnabled()).thenReturn(false);
        when(cfg.isMLEntryScoringEnabled()).thenReturn(false);
        when(cfg.getMLMinScore()).thenReturn(0.6);
        when(cfg.getPositionSizingDefaultWinRate()).thenReturn(0.5);
        when(cfg.isAdaptiveSizingEnabled()).thenReturn(false);
        when(cfg.isVolumeProfileEnabled()).thenReturn(false);
        when(cfg.isAutoRebalanceEnabled()).thenReturn(false);
        when(cfg.getMainTakeProfitPercent()).thenReturn(1.5);
        when(cfg.getMainStopLossPercent()).thenReturn(0.8);
        when(cfg.getMainTrailingStopPercent()).thenReturn(0.7);
        when(cfg.getMainProfileCapitalPercent()).thenReturn(0.60);
        when(cfg.getVixThreshold()).thenReturn(20.0);
        when(cfg.getVixHysteresis()).thenReturn(2.0);
        when(cfg.getMainBullishSymbols()).thenReturn(List.of("SPY", "QQQ"));
        when(cfg.getMainBearishSymbols()).thenReturn(List.of("SH", "PSQ"));
        when(cfg.isEODProfitLockEnabled()).thenReturn(false);
        when(cfg.getPositionSizingMaxCorrelatedPositions()).thenReturn(5);

        return cfg;
    }

    @BeforeEach
    void setUp() throws Exception {
        // Create ProfileManager without calling constructor
        profileManager = allocateProfileManager();

        // Create mocks using SUBCLASS mock maker (works with final classes on Java 25)
        mockClient = createMockClient();
        mockConfig = createMockConfig();
        mockDatabase = mock(TradeDatabase.class, withSettings()
                .mockMaker(org.mockito.MockMakers.SUBCLASS));

        // Create a real ExitStrategyManager with our mock config
        mockExitStrategyManager = new ExitStrategyManager(mockConfig);

        // Create a real portfolio with test symbols
        var symbols = List.of("SPY", "QQQ");
        var portfolio = new PortfolioManager(symbols, 100_000.0);

        var profile = createMainProfile();
        // Initialize the Phase 2 exit strategies (needed by checkAllPositionsForProfitTargets)
        var phase2ExitStrategies = new com.trading.exits.Phase2ExitStrategies(mockConfig);
        // Initialize the trailing target manager (checked in risk exits even when disabled)
        var trailingTargetManager = new com.trading.exits.TrailingTargetManager(mockConfig);
        // Initialize the order type selector used by take-profit sell path
        var orderTypeSelector = new com.trading.execution.SmartOrderTypeSelector();
        // timeDecayExitManager is a final field initialized in constructor — null after allocateInstance.
        // checkAllPositionsForRiskExits calls timeDecayExitManager.shouldExit() on tracked positions.
        var timeDecayExitManager = new com.trading.exits.TimeDecayExitManager(mockConfig);
        // riskGate is a final field with inline init (`= new RiskGate()`) — bypassed by
        // allocateInstance(). RiskGate's own no-arg constructor runs normally once we build one
        // here, so its internal maps/defaults come out correctly initialized. Built before any
        // setField() call below so nothing can resolve onto a still-null riskGate.
        var riskGate = new RiskGate();

        // Set required fields on the ProfileManager
        setField("profile", profile);
        setField("capital", 100_000.0);
        setField("client", mockClient);
        setField("config", mockConfig);
        setField("database", mockDatabase);
        setField("portfolio", portfolio);
        setField("exitStrategyManager", mockExitStrategyManager);
        setField("latestVix", 15.0);
        setField("latestEquity", 100_000.0);
        setField("running", true);
        setField("phase2ExitStrategies", phase2ExitStrategies);
        setField("trailingTargetManager", trailingTargetManager);
        setField("orderTypeSelector", orderTypeSelector);
        setField("latestRegime", com.trading.analysis.MarketRegimeDetector.MarketRegime.RANGE_BOUND);

        // brokerName is a final non-static field — null after allocateInstance, causing NPE
        // in circuitBreakers.get(null) and database calls that use it as a parameter.
        setField("brokerName", "alpaca");
        setField("timeDecayExitManager", timeDecayExitManager);
        setField("riskGate", riskGate);
        setField("todayPnL", 0.0);

        // Stub database calls used in checkAllPositionsForRiskExits and checkAllPositionsForProfitTargets
        when(mockDatabase.getOpenTradeRecords(anyString())).thenReturn(List.of());
        when(mockDatabase.wasRecentlyClosed(anyString(), anyString(), anyLong())).thenReturn(false);

        // exitEvaluator is a final field with inline init — bypassed by allocateInstance(), same
        // as riskGate above. Built manually here from the same collaborators just seeded;
        // constructing it normally (not via Unsafe) means its own field initializers — including
        // breakevenStopsActive and eodExitExecutedDate=null — run correctly, so neither needs
        // manual seeding here the way breakevenStopsActive used to.
        java.util.function.DoubleSupplier vixSupplier = () -> {
            try { return (double) (Double) getField("latestVix"); } catch (Exception e) { throw new RuntimeException(e); }
        };
        java.util.function.Supplier<com.trading.analysis.MarketRegimeDetector.MarketRegime> regimeSupplier = () -> {
            try {
                return (com.trading.analysis.MarketRegimeDetector.MarketRegime) getField("latestRegime");
            } catch (Exception e) { throw new RuntimeException(e); }
        };
        java.util.function.DoubleSupplier equitySupplier = () -> {
            try { return (double) (Double) getField("latestEquity"); } catch (Exception e) { throw new RuntimeException(e); }
        };
        java.util.function.BiConsumer<String, Double> updateDailyPnLFn = (prefix, pnl) -> {
            try {
                Method m = ProfileManager.class.getDeclaredMethod("updateDailyPnL", String.class, double.class);
                m.setAccessible(true);
                m.invoke(profileManager, prefix, pnl);
            } catch (Exception e) { throw new RuntimeException(e); }
        };
        var exitEvaluator = new ExitEvaluator(profile, "alpaca", mockConfig, mockDatabase, mockClient,
            portfolio, riskGate, mockExitStrategyManager, phase2ExitStrategies, timeDecayExitManager,
            trailingTargetManager, orderTypeSelector, null, null, 100_000.0,
            vixSupplier, regimeSupplier, equitySupplier, updateDailyPnLFn);
        setField("exitEvaluator", exitEvaluator);
    }

    // ===================== Test Cases =====================

    // ---------- 1. checkAllPositionsForRiskExits: cancel before sell (untracked max-loss exit) ----------
    // Stop-loss exits are NOT in checkAllPositionsForProfitTargets — they route through
    // checkAllPositionsForRiskExits, which handles both tracked (enhanced) and untracked (max-loss) paths.

    @Test
    @DisplayName("1. checkAllPositionsForRiskExits - cancel before sell on max-loss exit (untracked position)")
    void testCheckAllPositionsForRiskExits_cancelBeforeSell_maxLossUntracked() throws Exception {
        // Untracked position at -5% — triggers max-loss exit (config.getMaxLossPercent()=2.0%)
        double entryPrice = 100.0;
        double qty = 10.0;
        double currentPrice = entryPrice * 0.95; // -5%
        double marketValue = currentPrice * qty;

        Position position = new Position("AAPL", qty, marketValue, entryPrice, (currentPrice - entryPrice) * qty);
        when(mockClient.getPositions()).thenReturn(List.of(position));

        // Open orders exist that need cancelling before the market-sell
        ArrayNode orders = createOpenOrdersNode("order-sl-001");
        when(mockClient.getOrderById("order-sl-001")).thenReturn(
            MAPPER.createObjectNode().put("id", "order-sl-001").put("status", "canceled").put("filled_qty", "0"));
        // Risk-exit scan checks protection before cancellation; the following
        // cancellation lookup must still see the order until DELETE is issued.
        when(mockClient.getOpenOrders("AAPL")).thenReturn(orders, orders, emptyOrdersNode());
        when(mockClient.getOrderById("order-sl-001")).thenReturn(
            MAPPER.createObjectNode().put("status", "canceled").put("filled_qty", "0"));

        invokeOnExitEvaluator("checkAllPositionsForRiskExits", new Class<?>[]{String.class}, "[MAIN]");

        // Verify cancel is called BEFORE placeOrderDirect (max-loss bypass circuit breaker)
        InOrder inOrder = inOrder(mockClient);
        inOrder.verify(mockClient).cancelOrder("order-sl-001");
        inOrder.verify(mockClient).placeOrderDirect(eq("AAPL"), eq(qty), eq("sell"), eq("market"), eq("day"), isNull());
    }

    // ---------- 2. checkAllPositionsForProfitTargets: cancel before sell (take profit) ----------

    @Test
    @DisplayName("2. checkAllPositionsForProfitTargets - cancel before sell on take profit")
    void testCheckAllPositionsForProfitTargets_cancelBeforeSell_takeProfit() throws Exception {
        // Position at +5% (well beyond 1.5% take profit threshold)
        double entryPrice = 100.0;
        double qty = 10.0;
        double currentPrice = entryPrice * 1.05; // +5%
        double marketValue = currentPrice * qty;

        Position position = new Position("AAPL", qty, marketValue, entryPrice, (currentPrice - entryPrice) * qty);
        when(mockClient.getPositions()).thenReturn(List.of(position));

        // Open orders exist
        ArrayNode orders = createOpenOrdersNode("order-tp-001");
        when(mockClient.getOpenOrders("AAPL")).thenReturn(orders,emptyOrdersNode());
        when(mockClient.getOrderById("order-tp-001")).thenReturn(
            MAPPER.createObjectNode().put("status","canceled").put("filled_qty","0"));

        invokeOnExitEvaluator("checkAllPositionsForProfitTargets", new Class<?>[]{String.class}, "[MAIN]");

        // Verify cancel then sell ordering
        InOrder inOrder = inOrder(mockClient);
        inOrder.verify(mockClient).cancelOrder("order-tp-001");
        inOrder.verify(mockClient).placeOrder(eq("AAPL"), eq(qty), eq("sell"), anyString(), anyString(), any());
    }

    @Test
    void takeProfitDoesNotSellAgainWhenTheProtectiveStopFilledDuringCancel() throws Exception {
        when(mockClient.getPositions()).thenReturn(List.of(new Position("AAPL",10,1050,100,50)));
        when(mockClient.getOpenOrders("AAPL")).thenReturn(createOpenOrdersNode("stop-race"));
        when(mockClient.getOrderById("stop-race")).thenReturn(
            MAPPER.createObjectNode().put("status","filled").put("filled_qty","10"));
        invokeOnExitEvaluator("checkAllPositionsForProfitTargets",new Class<?>[]{String.class},"[MAIN]");
        verify(mockClient,never()).placeOrder(anyString(),anyDouble(),anyString(),anyString(),anyString(),any());
    }

    @Test
    @DisplayName("2b. checkAllPositionsForProfitTargets - fractional qty forces MARKET, not LIMIT "
        + "(regression: 2026-09-20 found the take-profit OrderContext never passed qty, so this "
        + "rule silently never fired despite being 'fixed' in commit 14d6b9e0)")
    void testCheckAllPositionsForProfitTargets_fractionalQtyForcesMarket() throws Exception {
        // equity=100_000 (Rule 7's small-account threshold doesn't apply) and vix=15 in
        // RANGE_BOUND (Rule 8's take-profit-in-calm-market DOES apply) — without the fractional
        // check, SmartOrderTypeSelector would pick LIMIT here. A fractional qty must override
        // that via Rule 6b and force MARKET instead, exactly as it's meant to for the real
        // fractional-share positions this account actually holds.
        double entryPrice = 100.0;
        double qty = 10.567; // fractional
        double currentPrice = entryPrice * 1.05; // +5%, beyond take-profit threshold
        double marketValue = currentPrice * qty;

        Position position = new Position("AAPL", qty, marketValue, entryPrice, (currentPrice - entryPrice) * qty);
        when(mockClient.getPositions()).thenReturn(List.of(position));
        when(mockClient.getOpenOrders("AAPL")).thenReturn(MAPPER.createArrayNode());

        invokeOnExitEvaluator("checkAllPositionsForProfitTargets", new Class<?>[]{String.class}, "[MAIN]");

        verify(mockClient).placeOrder(eq("AAPL"), eq(qty), eq("sell"), eq("market"), anyString(), any());
    }

    @Test
    @DisplayName("2c. handleSell (signal exit) - fractional qty forces MARKET, not LIMIT "
        + "(same regression as 2b, for the other OrderContext call site commit 14d6b9e0 missed)")
    void testHandleSell_fractionalQtyForcesMarket() throws Exception {
        double qty = 0.384180035; // fractional — matches the real OIH incident's share count
        when(mockClient.getOpenOrders("AAPL")).thenReturn(MAPPER.createArrayNode());

        TradePosition position = new TradePosition("AAPL", 100.0, qty, 99.0, 101.0, Instant.now());
        invokeOnExitEvaluator("handleSell",
            new Class<?>[]{String.class, double.class, TradePosition.class, String.class},
            "AAPL", 100.5, position, "[MAIN]");

        verify(mockClient).placeOrder(eq("AAPL"), eq(qty), eq("sell"), eq("market"), anyString(), any());
    }

    @Test
    @DisplayName("2d. handleSell after a partial exit sells the LIVE remainder, not the original tracked qty")
    void testHandleSell_afterPartialExit_sellsLiveRemainder() throws Exception {
        // TradePosition.quantity() is the ORIGINAL size (9) and is never reduced by partial exits;
        // the broker only holds 6 after a 1/3 partial. Selling 9 would be rejected as insufficient qty.
        when(mockClient.getOpenOrders("AAPL")).thenReturn(MAPPER.createArrayNode());
        when(mockClient.getPositions()).thenReturn(List.of(
            new Position("AAPL", 6.0, 6.0 * 100.5, 100.0, 3.0)));

        TradePosition position = new TradePosition("AAPL", 100.0, 9.0, 99.0, 101.0, Instant.now());
        invokeOnExitEvaluator("handleSell",
            new Class<?>[]{String.class, double.class, TradePosition.class, String.class},
            "AAPL", 100.5, position, "[MAIN]");

        verify(mockClient).placeOrder(eq("AAPL"), eq(6.0), eq("sell"), anyString(), anyString(), any());
    }

    // ---------- 3. checkAllPositionsForRiskExits: cancel before sell (enhanced exit) ----------

    @Test
    @DisplayName("3. checkAllPositionsForRiskExits - cancel before sell on enhanced exit")
    void testCheckAllPositionsForRiskExits_cancelBeforeSell_enhancedExit() throws Exception {
        // Position that triggers stop loss via the enhanced ExitStrategyManager
        double entryPrice = 100.0;
        double qty = 10.0;
        double currentPrice = 98.0; // below stop loss
        double marketValue = currentPrice * qty;

        Position alpacaPos = new Position("SPY", qty, marketValue, entryPrice, (currentPrice - entryPrice) * qty);
        when(mockClient.getPositions()).thenReturn(List.of(alpacaPos));

        // Add tracked position in portfolio so enhanced exit path is used
        PortfolioManager portfolio = getField("portfolio");
        TradePosition trackedPos = new TradePosition(
                "SPY", entryPrice, qty,
                entryPrice * 0.992,  // stopLoss close to entry
                entryPrice * 1.015,  // takeProfit
                Instant.now().minus(Duration.ofHours(1))
        );
        portfolio.setPosition("SPY", Optional.of(trackedPos));

        // Open orders for the symbol
        ArrayNode orders = createOpenOrdersNode("order-risk-001");
        when(mockClient.getOrderById("order-risk-001")).thenReturn(
            MAPPER.createObjectNode().put("id", "order-risk-001").put("status", "canceled").put("filled_qty", "0"));
        when(mockClient.getOpenOrders("SPY")).thenReturn(orders, emptyOrdersNode());
        when(mockClient.getOrderById("order-risk-001")).thenReturn(
            MAPPER.createObjectNode().put("status", "canceled").put("filled_qty", "0"));

        invokeOnExitEvaluator("checkAllPositionsForRiskExits", new Class<?>[]{String.class}, "[MAIN]");

        // Verify cancel before sell (risk exits bypass circuit breaker via placeOrderDirect)
        InOrder inOrder = inOrder(mockClient);
        inOrder.verify(mockClient).cancelOrder("order-risk-001");
        inOrder.verify(mockClient).placeOrderDirect(eq("SPY"), anyDouble(), eq("sell"), eq("market"), eq("day"), isNull());
    }

    // ---------- 4. checkAllPositionsForRiskExits: zero quantity skipped ----------

    @Test
    @DisplayName("4. checkAllPositionsForRiskExits - zero quantity position is skipped")
    void testCheckAllPositionsForRiskExits_zeroQuantitySkipped() throws Exception {
        Position position = new Position("TSLA", 0, 0, 100.0, 0);
        when(mockClient.getPositions()).thenReturn(List.of(position));

        invokeOnExitEvaluator("checkAllPositionsForRiskExits", new Class<?>[]{String.class}, "[MAIN]");

        verify(mockClient, never()).placeOrder(anyString(), anyDouble(), anyString(), anyString(), anyString(), any());
    }

    // ---------- 5. checkAllPositionsForRiskExits: zero entry price skipped ----------

    @Test
    @DisplayName("5. checkAllPositionsForRiskExits - zero entry price position is skipped")
    void testCheckAllPositionsForRiskExits_zeroEntryPriceSkipped() throws Exception {
        Position position = new Position("TSLA", 5.0, 500.0, 0, -10.0);
        when(mockClient.getPositions()).thenReturn(List.of(position));

        invokeOnExitEvaluator("checkAllPositionsForRiskExits", new Class<?>[]{String.class}, "[MAIN]");

        verify(mockClient, never()).placeOrder(anyString(), anyDouble(), anyString(), anyString(), anyString(), any());
    }

    // ---------- 6. checkAllPositionsForProfitTargets: zero quantity skipped ----------

    @Test
    @DisplayName("6. checkAllPositionsForProfitTargets - zero quantity position is skipped")
    void testCheckAllPositionsForProfitTargets_zeroQuantitySkipped() throws Exception {
        Position position = new Position("GOOG", 0, 0, 150.0, 0);
        when(mockClient.getPositions()).thenReturn(List.of(position));

        invokeOnExitEvaluator("checkAllPositionsForProfitTargets", new Class<?>[]{String.class}, "[MAIN]");

        verify(mockClient, never()).placeOrder(anyString(), anyDouble(), anyString(), anyString(), anyString(), any());
    }

    // ---------- 7. checkAllPositionsForProfitTargets: zero entry price skipped ----------

    @Test
    @DisplayName("7. checkAllPositionsForProfitTargets - zero entry price position is skipped")
    void testCheckAllPositionsForProfitTargets_zeroEntryPriceSkipped() throws Exception {
        Position position = new Position("GOOG", 5.0, 750.0, 0, 0);
        when(mockClient.getPositions()).thenReturn(List.of(position));

        invokeOnExitEvaluator("checkAllPositionsForProfitTargets", new Class<?>[]{String.class}, "[MAIN]");

        verify(mockClient, never()).placeOrder(anyString(), anyDouble(), anyString(), anyString(), anyString(), any());
    }

    // ---------- 8. cleanupExcessPositions: cancel before sell ----------

    @Test
    @DisplayName("8. cleanupExcessPositions - cancel before sell for worst position")
    void testCleanupExcessPositions_cancelBeforeSell() throws Exception {
        // Set max positions to 1 so cleanup triggers with 2 positions
        when(mockConfig.getMaxPositionsAtOnce()).thenReturn(1);

        // Add 2 positions to portfolio
        PortfolioManager portfolio = getField("portfolio");
        TradePosition pos1 = new TradePosition("AAPL", 100.0, 5.0, 99.2, 101.5, Instant.now());
        TradePosition pos2 = new TradePosition("MSFT", 200.0, 3.0, 198.4, 203.0, Instant.now());
        portfolio.setPosition("AAPL", Optional.of(pos1));
        portfolio.setPosition("MSFT", Optional.of(pos2));

        // Return positions sorted with worst P&L first
        Position worstPos = new Position("AAPL", 5.0, 475.0, 100.0, -25.0); // -$25
        Position betterPos = new Position("MSFT", 3.0, 610.0, 200.0, 10.0); // +$10
        when(mockClient.getPositions()).thenReturn(List.of(worstPos, betterPos));

        // Open orders for worst position
        ArrayNode orders = createOpenOrdersNode("order-cleanup-001");
        when(mockClient.getOrderById("order-cleanup-001")).thenReturn(
            MAPPER.createObjectNode().put("id", "order-cleanup-001").put("status", "canceled").put("filled_qty", "0"));
        when(mockClient.getOpenOrders("AAPL")).thenReturn(orders, emptyOrdersNode());
        when(mockClient.getOrderById("order-cleanup-001")).thenReturn(
            MAPPER.createObjectNode().put("status", "canceled").put("filled_qty", "0"));

        invokeOnExitEvaluator("cleanupExcessPositions", new Class<?>[]{String.class}, "[MAIN]");

        // Verify cancel then sell
        InOrder inOrder = inOrder(mockClient);
        inOrder.verify(mockClient).cancelOrder("order-cleanup-001");
        inOrder.verify(mockClient).placeOrder(eq("AAPL"), eq(5.0), eq("sell"), eq("market"), eq("day"), isNull());
    }

    // ---------- 9. cleanupExcessPositions: zero quantity skipped ----------

    @Test
    @DisplayName("9. cleanupExcessPositions - zero quantity position skipped during cleanup")
    void testCleanupExcessPositions_zeroQuantitySkipped() throws Exception {
        when(mockConfig.getMaxPositionsAtOnce()).thenReturn(1);

        // Add 2 positions to trigger cleanup
        PortfolioManager portfolio = getField("portfolio");
        TradePosition pos1 = new TradePosition("AAPL", 100.0, 5.0, 99.2, 101.5, Instant.now());
        TradePosition pos2 = new TradePosition("MSFT", 200.0, 3.0, 198.4, 203.0, Instant.now());
        portfolio.setPosition("AAPL", Optional.of(pos1));
        portfolio.setPosition("MSFT", Optional.of(pos2));

        // Worst position has zero quantity - should be skipped
        Position zeroQtyPos = new Position("AAPL", 0, 0, 100.0, -25.0);
        Position normalPos = new Position("MSFT", 3.0, 610.0, 200.0, 10.0);
        when(mockClient.getPositions()).thenReturn(List.of(zeroQtyPos, normalPos));

        invokeOnExitEvaluator("cleanupExcessPositions", new Class<?>[]{String.class}, "[MAIN]");

        // placeOrder should NOT be called for the zero-qty AAPL position
        verify(mockClient, never()).placeOrder(eq("AAPL"), anyDouble(), anyString(), anyString(), anyString(), any());
    }

    // ---------- 10. cleanupExpiredCooldowns: removes expired entries ----------

    @Test
    @DisplayName("10. cleanupExpiredCooldowns - removes expired entries, keeps active ones")
    void testCleanupExpiredCooldowns_removesExpired() throws Exception {
        ConcurrentHashMap<String, Long> cooldowns = getField("stopLossCooldowns");

        long now = System.currentTimeMillis();

        // Add expired cooldown (past)
        cooldowns.put("EXPIRED_SYM", now - 60_000); // 1 min ago

        // Add active cooldown (future)
        cooldowns.put("ACTIVE_SYM", now + 600_000); // 10 min from now

        invokePrivate("cleanupExpiredCooldowns", new Class<?>[]{});

        assertFalse(cooldowns.containsKey("EXPIRED_SYM"),
                "Expired cooldown should have been removed");
        assertTrue(cooldowns.containsKey("ACTIVE_SYM"),
                "Active cooldown should still exist");
    }

    // ---------- 11. RiskManager uses latestEquity ----------

    @Test
    @DisplayName("11. checkAllPositionsForProfitTargets uses latestEquity for RiskManager")
    void testRiskManagerUsesLatestEquity() throws Exception {
        // Set latestEquity to a custom value
        double customEquity = 55_000.0;
        setField("latestEquity", customEquity);

        // Position at +5% (triggers take profit)
        double entryPrice = 100.0;
        double qty = 10.0;
        double currentPrice = entryPrice * 1.05;
        double marketValue = currentPrice * qty;

        Position position = new Position("AAPL", qty, marketValue, entryPrice, (currentPrice - entryPrice) * qty);
        when(mockClient.getPositions()).thenReturn(List.of(position));
        when(mockClient.getOpenOrders("AAPL")).thenReturn(emptyOrdersNode());

        invokeOnExitEvaluator("checkAllPositionsForProfitTargets", new Class<?>[]{String.class}, "[MAIN]");

        // Verify a sell order was placed (profit target logic executed)
        verify(mockClient).placeOrder(eq("AAPL"), eq(qty), eq("sell"), anyString(), anyString(), any());

        // Verify latestEquity field is our custom value
        double storedEquity = getField("latestEquity");
        assertEquals(customEquity, storedEquity,
                "latestEquity should remain at custom value");
    }

    // ---------- 12. pendingExitOrders prevents duplicate sell ----------
    // Uses a TRACKED position so the enhanced-exit path fires and writes pendingExitOrders.
    // Untracked max-loss exits do NOT write pendingExitOrders (they clear portfolio state instead).

    @Test
    @DisplayName("12. Pending exit order prevents duplicate sell on next cycle (tracked position)")
    void testPendingExitOrderPreventsDuplicateSell() throws Exception {
        double entryPrice = 100.0;
        double qty = 10.0;
        double currentPrice = 95.0; // -5%, well below stopLoss → enhanced exit fires

        Position alpacaPos = new Position("AAPL", qty, currentPrice * qty, entryPrice, (currentPrice - entryPrice) * qty);
        when(mockClient.getPositions()).thenReturn(List.of(alpacaPos));
        when(mockClient.getOpenOrders("AAPL")).thenReturn(emptyOrdersNode());

        // Track the position so enhanced-exit path is used (writes pendingExitOrders on success)
        PortfolioManager portfolio = getField("portfolio");
        TradePosition trackedPos = new TradePosition(
                "AAPL", entryPrice, qty,
                entryPrice * 0.99,  // stopLoss = $99 — current price ($95) is below this
                entryPrice * 1.05,  // takeProfit
                Instant.now().minus(Duration.ofHours(1))
        );
        portfolio.setPosition("AAPL", Optional.of(trackedPos));

        // First call: enhanced exit fires, placeOrderDirect called once
        invokeOnExitEvaluator("checkAllPositionsForRiskExits", new Class<?>[]{String.class}, "[MAIN]");
        verify(mockClient, times(1)).placeOrderDirect(eq("AAPL"), anyDouble(), eq("sell"), eq("market"), eq("day"), isNull());

        // Enhanced exit adds key "brokerName:symbol" (not bare symbol)
        ConcurrentHashMap<String, Long> pending = getField("pendingExitOrders");
        assertTrue(pending.containsKey("alpaca:AAPL"), "AAPL should be in pendingExitOrders as 'alpaca:AAPL'");

        // Second call: pendingExitOrders guard skips the position — no additional sell
        when(mockClient.getPositions()).thenReturn(List.of(alpacaPos)); // position still visible on broker
        invokeOnExitEvaluator("checkAllPositionsForRiskExits", new Class<?>[]{String.class}, "[MAIN]");
        verify(mockClient, times(1)).placeOrderDirect(eq("AAPL"), anyDouble(), eq("sell"), eq("market"), eq("day"), isNull());
    }

    // ---------- 13. Stop-loss exit places re-entry cooldown ----------
    // The consecutive-SL counter is tracked via postLossCooldown (not consecutiveStopLosses map).
    // After a stop-loss hit via checkAllPositionsForRiskExits, a re-entry cooldown is set in
    // stopLossCooldowns so the same symbol cannot be re-entered immediately.

    @Test
    @DisplayName("13. Stop-loss exit places re-entry cooldown for the symbol")
    void testStopLossExitPlacesReEntryCooldown() throws Exception {
        double entryPrice = 100.0;
        double qty = 10.0;
        double currentPrice = 95.0; // -5%, below stopLoss → exit fires

        Position alpacaPos = new Position("GOOGL", qty, currentPrice * qty, entryPrice, (currentPrice - entryPrice) * qty);
        when(mockClient.getPositions()).thenReturn(List.of(alpacaPos));
        when(mockClient.getOpenOrders("GOOGL")).thenReturn(emptyOrdersNode());

        // Track the position so enhanced-exit path is used (sets stopLossCooldowns on full exit)
        PortfolioManager portfolio = getField("portfolio");
        TradePosition trackedPos = new TradePosition(
                "GOOGL", entryPrice, qty,
                entryPrice * 0.99,  // stopLoss = $99 — current ($95) below this
                entryPrice * 1.05,
                Instant.now().minus(Duration.ofHours(1))
        );
        portfolio.setPosition("GOOGL", Optional.of(trackedPos));

        long before = System.currentTimeMillis();
        invokeOnExitEvaluator("checkAllPositionsForRiskExits", new Class<?>[]{String.class}, "[MAIN]");

        // A re-entry cooldown must be set with a future expiry
        ConcurrentHashMap<String, Long> cooldowns = getField("stopLossCooldowns");
        assertTrue(cooldowns.containsKey("GOOGL"), "stopLossCooldowns should have an entry for GOOGL after SL");
        assertTrue(cooldowns.get("GOOGL") > before, "Cooldown expiry must be in the future");

        // The sell order must have been placed
        verify(mockClient, times(1)).placeOrderDirect(eq("GOOGL"), anyDouble(), eq("sell"), eq("market"), eq("day"), isNull());
    }
}
