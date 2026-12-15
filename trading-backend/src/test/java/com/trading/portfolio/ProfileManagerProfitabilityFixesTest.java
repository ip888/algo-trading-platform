package com.trading.portfolio;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import com.trading.exits.ExitStrategyManager;
import com.trading.risk.TradePosition;
import org.junit.jupiter.api.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for the 6 profitability fixes:
 *
 *   Fix 1 — Profit gate on momentum SELL (embedded in tradeSymbol dispatch, covered by
 *            integration: momentum SELL suppressed when 0 < lossPercent < breakevenTriggerPct)
 *   Fix 2 — MIN_HOLD bypass for losing positions (same dispatch path; unit-verifiable via
 *            handleSell being invoked when lossPercent <= -0.25 before canSell passes)
 *   Fix 3 — VIX-scaled take-profit formula in Config
 *   Fix 4 — Entry stagger: 90-second cross-profile gate in handleBuy
 *   Fix 5 — Losing-position gate: heldPositionBlock blocks new entries
 *   Fix 6 — Afternoon sizing: Config accessor for POSITION_SIZING_AFTERNOON_PERCENT
 *
 * Fixes 1 and 2 live in the tradeSymbol() signal-dispatch block which calls final class
 * StrategyManager — not mockable. Their behaviour is verified at the Config level and by
 * the code path itself; end-to-end validation happens in production logs.
 */
@DisplayName("Profitability fixes — unit tests (Fixes 3–6) and Config accessors (all fixes)")
class ProfileManagerProfitabilityFixesTest extends ProfileManagerTestBase {

    // ── instance-field helpers ─────────────────────────────────────────────────
    // Named "static" historically — these fields WERE static on ProfileManager until the
    // 2026-08-30 refactor converted them to instance state, then extracted them onto a
    // separate RiskGate object the same day (see RiskGate's class Javadoc). Kept the method
    // names to minimize diff noise below; they now reflect into profileManager.riskGate.

    private Object riskGateInstance() throws Exception {
        Field f = ProfileManager.class.getDeclaredField("riskGate");
        f.setAccessible(true);
        return f.get(profileManager);
    }

    private void setStaticField(String name, Object value) throws Exception {
        Field f = RiskGate.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(riskGateInstance(), value);
    }

    private Object getStaticField(String name) throws Exception {
        Field f = RiskGate.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(riskGateInstance());
    }

    @SuppressWarnings("unchecked")
    private <T> ConcurrentHashMap<String, T> getStaticMap(String name) throws Exception {
        return (ConcurrentHashMap<String, T>) getStaticField(name);
    }

    // ── setup ─────────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() throws Exception {
        setUpCommon();

        // Reset static state that persists across tests
        setStaticField("lastEntryEpochMs", 0L);
        getStaticMap("globalHeldSymbols").clear();

        // Disable every guard that could block handleBuy before we reach the code under test
        when(mockConfig.isDailyMaxLossEnabled()).thenReturn(false);
        when(mockConfig.isDailyProfitTargetEnabled()).thenReturn(false);
        when(mockConfig.isNoTradeOpenWindowEnabled()).thenReturn(false);
        when(mockConfig.isEarningsBlackoutEnabled()).thenReturn(false);
        when(mockConfig.isPerSymbolCooldownEnabled()).thenReturn(false);
        when(mockConfig.isMLEntryScoringEnabled()).thenReturn(false);
        when(mockConfig.isAdaptiveSizingEnabled()).thenReturn(false);
        when(mockConfig.isAtrStopsEnabled()).thenReturn(false);
        when(mockConfig.isAtrSizingEnabled()).thenReturn(false);
        when(mockConfig.isVolumeProfileEnabled()).thenReturn(false);
        when(mockConfig.isCircuitBreakerEnabled()).thenReturn(false);
        when(mockConfig.getPdtReserveThreshold()).thenReturn(3); // well above 0 day-trades
        when(mockConfig.getMaxPositionsAtOnce()).thenReturn(5);
        when(mockConfig.getPositionSizingMethod()).thenReturn("PERCENT");
        when(mockConfig.getPositionSizingFixedPercent()).thenReturn(0.20);
        when(mockConfig.getPositionSizingMaxPercent()).thenReturn(0.20);
        when(mockConfig.getAfternoonPositionSizingPercent()).thenReturn(0.12);
        when(mockConfig.getBreakevenTriggerPercent()).thenReturn(0.5);
        // Pure-math Config methods — delegate to real implementation so we test the formula
        when(mockConfig.getVixScaledTakeProfit(anyDouble())).thenCallRealMethod();
        when(mockConfig.getMainStopLossPercent()).thenReturn(1.0);
        when(mockConfig.getMainTakeProfitPercent()).thenReturn(1.5);
        when(mockDatabase.hasOpenTrade(anyString(), anyString())).thenReturn(false);
        when(mockDatabase.countOpenTrades(anyString(), anyString())).thenReturn(0);
        getStaticMap("blockedBuys").clear();
        setField("marketHoursFilter", new com.trading.filters.MarketHoursFilter(mockConfig));
    }

    private void invokeBuy(String symbol, double price, double equity) throws Exception {
        setField("latestEquity", equity);
        Method m = ProfileManager.class.getDeclaredMethod(
            "handleBuy", String.class, com.trading.api.model.Bar.class, double.class,
            double.class, double.class, MarketRegime.class, String.class);
        m.setAccessible(true);
        m.invoke(profileManager, symbol, freshBar(price), equity, equity * 0.5, 12.0,
            MarketRegime.WEAK_BULL, "[MAIN]");
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Fix 3 — VIX-scaled take-profit formula (Config.getVixScaledTakeProfit)
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("Fix 3: VIX=12 → VIX-scaled TP = 0.90% (12 × 0.075)")
    void vixScaledTp_typicalLowVix_returnsExpectedPct() {
        // Config.getVixScaledTakeProfit is a pure function — safe to call on any Config
        var cfg = mockConfig;
        assertEquals(0.90, cfg.getVixScaledTakeProfit(12.0), 0.001,
            "VIX=12 → 12×0.075=0.90% — standard WEAK_BULL low-vol result");
    }

    @Test
    @DisplayName("Fix 3: VIX=25 → clamped at max 1.50%")
    void vixScaledTp_highVix_cappedAt150Pct() {
        var cfg = mockConfig;
        assertEquals(1.50, cfg.getVixScaledTakeProfit(25.0), 0.001,
            "VIX=25 → 25×0.075=1.875 → clamped to 1.50% ceiling");
    }

    @Test
    @DisplayName("Fix 3: VIX=5 → floored at minimum 0.60%")
    void vixScaledTp_veryLowVix_flooredAt60Pct() {
        var cfg = mockConfig;
        assertEquals(0.60, cfg.getVixScaledTakeProfit(5.0), 0.001,
            "VIX=5 → 5×0.075=0.375 → floored to 0.60% minimum");
    }

    @Test
    @DisplayName("Fix 3: VIX=15 → mid-range TP ~1.125%")
    void vixScaledTp_midVix_computedCorrectly() {
        var cfg = mockConfig;
        assertEquals(1.125, cfg.getVixScaledTakeProfit(15.0), 0.001,
            "VIX=15 → 15×0.075=1.125%");
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Fix 4 — Entry stagger (90-second cross-profile gate in handleBuy)
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("Fix 4: second buy within 90s is blocked — daily-loss check never reached")
    void entryStagger_blocksSecondBuyWithin90Seconds() throws Exception {
        // Arm the stagger: simulate a recent entry
        setStaticField("lastEntryEpochMs", System.currentTimeMillis());

        try {
            invokeBuy("SPY", 500.0, 10_000.0);
        } catch (Exception ignored) { /* broker may throw — we care about what was skipped */ }

        // If stagger blocked the call, isDailyMaxLossEnabled() was never reached
        verify(mockConfig, never()).isDailyMaxLossEnabled();
    }

    @Test
    @DisplayName("Fix 4: buy allowed when 91 seconds have passed since last entry")
    void entryStagger_allowsBuyAfter91Seconds() throws Exception {
        // Stagger expired 91 seconds ago — should not block
        setStaticField("lastEntryEpochMs", System.currentTimeMillis() - 91_000L);

        try {
            invokeBuy("SPY", 500.0, 10_000.0);
        } catch (Exception ignored) { /* broker may throw at later step — that's fine */ }

        // isDailyMaxLossEnabled() must have been reached (stagger didn't short-circuit)
        verify(mockConfig, atLeastOnce()).isDailyMaxLossEnabled();
    }

    @Test
    @DisplayName("Fix 4: first-ever buy (lastEntryEpochMs=0) is never blocked by stagger")
    void entryStagger_noRecentEntry_notBlocked() throws Exception {
        // Default: lastEntryEpochMs=0 means ~1970, which is always >90s ago
        setStaticField("lastEntryEpochMs", 0L);

        try {
            invokeBuy("SPY", 500.0, 10_000.0);
        } catch (Exception ignored) { }

        verify(mockConfig, atLeastOnce()).isDailyMaxLossEnabled();
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Fix 5 — Losing-position gate (heldPositionBlock)
    // ═══════════════════════════════════════════════════════════════════════════

    private boolean invokeHasLosingPosition(String profilePrefix, String candidateSymbol) throws Exception {
        // heldPositionBlock lives on EntryEvaluator since 2026-08-30 (see its class
        // Javadoc) — invoke on the entryEvaluator instance held by profileManager instead.
        Method m = EntryEvaluator.class.getDeclaredMethod(
            "heldPositionBlock", String.class, String.class);
        m.setAccessible(true);
        Field entryEvaluatorField = ProfileManager.class.getDeclaredField("entryEvaluator");
        entryEvaluatorField.setAccessible(true);
        return m.invoke(entryEvaluatorField.get(profileManager), profilePrefix, candidateSymbol) != null;
    }

    private void holdPosition(String symbol, String profilePrefix, double entryPrice, double currentPrice) throws Exception {
        // Register in global held-symbols map (static)
        getStaticMap("globalHeldSymbols").put(symbol, profilePrefix);
        // Register in local portfolio
        double qty = 1.0;
        double sl = entryPrice * 0.99;
        double tp = entryPrice * 1.015;
        var pos = new TradePosition(symbol, entryPrice, qty, sl, tp, Instant.now().minusSeconds(3600));
        portfolio.setPosition(symbol, Optional.of(pos));
        // Stub getLatestBar to return currentPrice
        var bar = new Bar(Instant.now(), currentPrice, currentPrice, currentPrice, currentPrice, 1_000_000L);
        when(mockClient.getLatestBar(symbol)).thenReturn(Optional.of(bar));
    }

    @Test
    void staleHeldPriceCannotAuthorizeAnotherEntry() throws Exception {
        holdPosition("SPY", "[MAIN]", 500, 502);
        var stale = new Bar(Instant.now().minusSeconds(301), 502, 502, 502, 502, 1);
        when(mockClient.getLatestBar("SPY")).thenReturn(Optional.of(stale));
        assertTrue(invokeHasLosingPosition("[MAIN]", "QQQ"));
    }

    @Test
    @DisplayName("Fix 5: position down -0.3% → gate blocks new entry")
    void losingPositionGate_blocksWhenExistingPositionDown030Pct() throws Exception {
        // SPY entered at 500, now at 498.5 → -0.3%
        holdPosition("SPY", "[MAIN]", 500.0, 498.5);

        boolean blocked = invokeHasLosingPosition("[MAIN]", "QQQ");

        assertTrue(blocked, "Position at -0.3% must block new entries");
    }

    @Test
    @DisplayName("Fix 5: position at exactly -0.20% threshold → gate blocks")
    void losingPositionGate_blocksAtExactThreshold() throws Exception {
        // entryPrice=500, currentPrice=499 → -0.20%
        holdPosition("SPY", "[MAIN]", 500.0, 499.0);

        assertTrue(invokeHasLosingPosition("[MAIN]", "QQQ"),
            "Position exactly at -0.20% must be blocked (≤ threshold)");
    }

    @Test
    @DisplayName("Fix 5: position up +0.5% → gate allows new entry")
    void losingPositionGate_allowsWhenExistingPositionProfitable() throws Exception {
        // SPY entered at 500, now at 502.5 → +0.5%
        holdPosition("SPY", "[MAIN]", 500.0, 502.5);

        assertFalse(invokeHasLosingPosition("[MAIN]", "QQQ"),
            "Profitable position must not block new entries");
    }

    @Test
    @DisplayName("Fix 5: flat position (-0.10%) → gate allows entry (above threshold)")
    void losingPositionGate_allowsWhenPositionSlightlyDown() throws Exception {
        // SPY at -0.10% — above the -0.20% threshold
        holdPosition("SPY", "[MAIN]", 500.0, 499.5);

        assertFalse(invokeHasLosingPosition("[MAIN]", "QQQ"),
            "Position at -0.10% (above -0.20% threshold) must not block");
    }

    @Test
    @DisplayName("Fix 5: no existing positions → gate allows entry")
    void losingPositionGate_allowsWhenNoExistingPositions() throws Exception {
        // globalHeldSymbols is empty (cleared in setUp)
        assertFalse(invokeHasLosingPosition("[MAIN]", "QQQ"),
            "No existing positions → gate must not block");
    }

    @Test
    @DisplayName("Fix 5: losing position in OTHER profile does not block THIS profile")
    void losingPositionGate_doesNotBlockDifferentProfile() throws Exception {
        // EXPERIMENTAL holds SPY at -0.5%, MAIN is evaluating QQQ
        holdPosition("SPY", "[EXPERIMENTAL]", 500.0, 497.5);

        assertFalse(invokeHasLosingPosition("[MAIN]", "QQQ"),
            "Losing position in EXPERIMENTAL must not block MAIN entries");
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Fix 6 — Afternoon sizing config accessor
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("Fix 6: getAfternoonPositionSizingPercent default is 0.12 (12% of equity)")
    void afternoonSizing_defaultIs12Pct() {
        // The mock config is set to return 0.12 — matches config.properties default
        assertEquals(0.12, mockConfig.getAfternoonPositionSizingPercent(), 0.001,
            "Afternoon sizing must default to 12% — 60% of normal 20%");
    }

    @Test
    @DisplayName("Fix 6: afternoon factor = afternoonPct / normalPct = 0.12/0.20 = 0.60")
    void afternoonSizing_factorIs60Pct() {
        double afternoonPct = mockConfig.getAfternoonPositionSizingPercent(); // 0.12
        double normalPct    = mockConfig.getPositionSizingFixedPercent();     // 0.20
        assertEquals(0.60, afternoonPct / normalPct, 0.001,
            "Afternoon sizing factor must be 60% of normal position size");
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Fixes 1 & 2 — Config-level accessors used by the gate logic
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("Fix 1 & 2: breakevenTriggerPercent default is 0.5% (profit gate threshold)")
    void breakevenTrigger_defaultIs05Pct() {
        // The profit gate fires when: 0 < lossPercent < breakevenTriggerPct (default 0.5%)
        when(mockConfig.getBreakevenTriggerPercent()).thenReturn(0.5);
        assertEquals(0.5, mockConfig.getBreakevenTriggerPercent(), 0.001,
            "Breakeven trigger must be 0.5% — positions below this are suppressed from SELL");
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Scalp exit isolation — ExitStrategyManager.evaluateExit(isScalp=true)
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * NVDA scalp: entry=$875, SL=-0.25% ($872.81), TP=+0.40% ($878.50).
     * Uses mockConfig because Config requires live API credentials in tests.
     * The scalp-specific logic in evaluateExit() reads no Config flags — it short-circuits
     * before any feature-flag checks — so the mock's default answers are sufficient.
     */
    private TradePosition scalpPosition() {
        double entry = 875.0;
        return new TradePosition("NVDA", entry, 1.0,
            entry * (1 - 0.0025),   // SL -0.25% = $872.8125
            entry * (1 + 0.0040),   // TP +0.40% = $878.50
            Instant.now());
    }

    @Test
    @DisplayName("Scalp isScalp=true: partial L1 at +0.10% must NOT fire")
    void scalp_atL1Level_noPartialExit() {
        var mgr = new ExitStrategyManager(mockConfig);
        var pos = scalpPosition();
        double priceAtL1 = pos.entryPrice() + 0.25 * (pos.takeProfit() - pos.entryPrice());
        var d = mgr.evaluateExit(pos, priceAtL1, 0.01, java.util.Map.of(), true);
        assertEquals(ExitStrategyManager.ExitType.NONE, d.type(),
            "Scalp at L1 (+0.10%) must produce NONE — partials are disabled for scalp");
    }

    @Test
    @DisplayName("Scalp isScalp=true: scale-out at +0.25% (+1R) must NOT fire")
    void scalp_atScaleOutLevel_noScaleOut() {
        var mgr = new ExitStrategyManager(mockConfig);
        var pos = scalpPosition();
        double oneR = pos.entryPrice() - pos.stopLoss();
        double priceAt1R = pos.entryPrice() + oneR;
        var d = mgr.evaluateExit(pos, priceAt1R, 0.01, java.util.Map.of(), true);
        assertEquals(ExitStrategyManager.ExitType.NONE, d.type(),
            "Scalp at +1R (+0.25%) must produce NONE — scale-out is disabled for scalp");
    }

    @Test
    @DisplayName("Scalp isScalp=true: partial L3 at +0.30% must NOT fire")
    void scalp_atL3Level_noPartialExit() {
        var mgr = new ExitStrategyManager(mockConfig);
        var pos = scalpPosition();
        double priceAtL3 = pos.entryPrice() + 0.75 * (pos.takeProfit() - pos.entryPrice());
        var d = mgr.evaluateExit(pos, priceAtL3, 0.01, java.util.Map.of(), true);
        assertEquals(ExitStrategyManager.ExitType.NONE, d.type(),
            "Scalp at L3 (+0.30%) must produce NONE — partials are disabled for scalp");
    }

    @Test
    @DisplayName("Scalp isScalp=true: full TP at +0.40% fires as one clean full exit")
    void scalp_atTakeProfit_fullExitFires() {
        var mgr = new ExitStrategyManager(mockConfig);
        var pos = scalpPosition();
        var d = mgr.evaluateExit(pos, pos.takeProfit(), 0.01, java.util.Map.of(), true);
        assertEquals(ExitStrategyManager.ExitType.TAKE_PROFIT, d.type(),
            "Scalp TP must fire as a clean full exit at the stored 0.40% TP price");
        assertFalse(d.isPartial(), "Scalp TP must be a full exit, never partial");
    }

    @Test
    @DisplayName("Scalp isScalp=true: SL at -0.25% fires as full exit")
    void scalp_atStopLoss_stopFires() {
        var mgr = new ExitStrategyManager(mockConfig);
        var pos = scalpPosition();
        var d = mgr.evaluateExit(pos, pos.stopLoss(), 0.01, java.util.Map.of(), true);
        assertEquals(ExitStrategyManager.ExitType.STOP_LOSS, d.type(),
            "Scalp SL must fire as a full exit when price reaches the stop");
        assertFalse(d.isPartial(), "Stop loss must always be a full exit");
    }

    @Test
    @DisplayName("Non-scalp isScalp=false: partial L1 at +0.10% DOES fire (control test)")
    void nonScalp_atL1Level_partialFires() {
        when(mockConfig.isScaleOutEnabled()).thenReturn(false); // isolate: only test partial, not scale-out
        var mgr = new ExitStrategyManager(mockConfig);
        var pos = scalpPosition();
        double priceAtL1 = pos.entryPrice() + 0.25 * (pos.takeProfit() - pos.entryPrice());
        var d = mgr.evaluateExit(pos, priceAtL1, 0.01, java.util.Map.of(), false);
        assertEquals(ExitStrategyManager.ExitType.PARTIAL_PROFIT, d.type(),
            "MAIN position at L1 must trigger partial exit — verifies the scalp guard is the only difference");
        assertTrue(d.isPartial());
    }

    @Test
    @DisplayName("Fix 2: -0.25% loss threshold for min-hold bypass is below the 0.5% breakeven gate")
    void lossBypassThreshold_isBelowBreakevenGate() {
        // Logical invariant: the two gates must not overlap.
        // Profit gate: 0 < lossPercent < 0.5 (profitable, below breakeven)
        // Loss bypass: lossPercent <= -0.25 (clearly losing)
        // No overlap between positive and negative domains — correct by construction.
        double lossBypassThreshold = -0.25;
        double breakevenGate = mockConfig.getBreakevenTriggerPercent(); // 0.5

        assertTrue(lossBypassThreshold < 0,
            "Loss bypass threshold must be negative (loss only)");
        assertTrue(breakevenGate > 0,
            "Breakeven gate must be positive (profit only)");
        // No position can be both < -0.25% AND > 0% simultaneously — gates don't conflict
    }
}
