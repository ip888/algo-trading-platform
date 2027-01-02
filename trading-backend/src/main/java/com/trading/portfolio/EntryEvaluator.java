package com.trading.portfolio;

import com.trading.ops.EntryBlockCode;

import com.trading.api.model.LiveBarQuality;
import com.trading.ai.SentimentAnalyzer;
import com.trading.ai.SignalPredictor;
import com.trading.analysis.CorrelationCalculator;
import com.trading.analysis.MarketBreadthAnalyzer;
import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.analysis.VolumeProfileAnalyzer;
import com.trading.api.ResilientBrokerClient;
import com.trading.config.Config;
import com.trading.filters.MarketHoursFilter;
import com.trading.persistence.TradeDatabase;
import com.trading.protection.PDTProtection;
import com.trading.scoring.MLEntryScorer;
import com.trading.strategy.TradingProfile;
import com.trading.websocket.TradingWebSocketHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * Evaluates every pre-sizing gate a candidate BUY must pass before {@link PositionSizer} even
 * runs: cross-profile exclusion, entry stagger, daily loss/profit circuit breakers, PDT
 * reservation, cooldowns, time-of-day windows, regime/VIX guards, earnings blackout, price
 * improvement, gap-down/intraday-downtrend/falling-knife filters, position limits, correlation
 * cap, pending-order dedup, and the AI sentiment/breadth/win-rate/ML-score/volume-profile/
 * ML-prediction filters.
 *
 * <p>Extracted 2026-08-30 from {@code ProfileManager.handleBuy()} as the fourth and final step
 * of the ProfileManager simplification (after RiskGate, PositionSizer, ExitEvaluator — see their
 * class Javadocs for the earlier steps). Like ExitEvaluator, this is a same-shape relocation:
 * every gate already had the form "check a condition, and on failure log + {@code return;}" — the
 * only change is that each {@code return;} became {@code return new Blocked(reason);} so the
 * caller (still {@code handleBuy}) can branch on it exactly where the old inline code returned.
 * No gate's condition, order, or logging changed.
 *
 * <p><b>What did NOT move:</b> the double-entry race guard (claims/releases
 * {@code riskGate.pendingBuySymbols()} across the whole of {@code handleBuy}, including order
 * placement) stays on ProfileManager — it's a lifecycle concern for the whole method, not a
 * single gate. {@code blockBuy()} and {@code hasSignificantlyLosingPosition()} moved here since
 * every caller was a gate below; {@code pendingEntryTimestamps}/{@code STALE_ENTRY_ORDER_MS}
 * likewise, since the pending-order gate was their only reader.
 */
final class EntryEvaluator {

    private static final Logger logger = LoggerFactory.getLogger(EntryEvaluator.class);

    /** Outcome of the full gate chain: either proceed to PositionSizer, or skip this entry. */
    sealed interface Result permits Pass, Blocked {}

    /** All gates passed — handleBuy should proceed to PositionSizer.evaluate(). */
    record Pass() implements Result {}

    /** A gate failed. {@code reason} is for diagnostics only — already logged by the gate. */
    record Blocked(EntryBlockCode category, String reason) implements Result {}

    private final TradingProfile profile;
    private final Config config;
    private final TradeDatabase database;
    private final ResilientBrokerClient client;
    private final PortfolioManager portfolio;
    private final RiskGate riskGate;
    private final PDTProtection pdtProtection;
    private final MarketHoursFilter marketHoursFilter;
    private final CorrelationCalculator correlationCalculator;
    private final SentimentAnalyzer sentimentAnalyzer;
    private final SignalPredictor signalPredictor;
    private final MarketBreadthAnalyzer marketBreadthAnalyzer;
    private final MLEntryScorer mlEntryScorer;
    private final VolumeProfileAnalyzer volumeProfileAnalyzer;

    /** Read-only here — owned by ProfileManager because the daily-loss/profit entry gates that stayed there read it directly too. */
    private final DoubleSupplier todayPnL;
    /** Written by ProfileManager's regime-tracking in runTradingCycle(); read-only here for the inverse-ETF persistence gate. */
    private final Supplier<Instant> bearishRegimeMarketStart;

    // Per-symbol: first-seen timestamp of a pending entry order, used to detect and cancel stale
    // orders (e.g. sandbox orders that never fill). Only the pending-order gate below reads/writes
    // this, so — unlike todayPnL/bearishRegimeMarketStart — it's owned outright here.
    private final java.util.concurrent.ConcurrentHashMap<String, Long> pendingEntryTimestamps
        = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long STALE_ENTRY_ORDER_MS = 30 * 60 * 1000L; // 30 minutes

    /**
     * Conservative replay/settlement-lag guard. Invalid/missing timestamps are treated
     * as unresolved BUYs, never as proof that another BUY is safe.
     */
    static boolean hasRecentBuy(com.fasterxml.jackson.databind.JsonNode orders, String symbol,
                                Instant now, java.time.Duration window) {
        if (orders == null || !orders.isArray()) {
            throw new IllegalArgumentException("Broker order history is not an array");
        }
        for (var order : orders) {
            if (!symbol.equalsIgnoreCase(order.path("symbol").asText("")) ||
                !"buy".equalsIgnoreCase(order.path("side").asText(""))) continue;
            String submitted = order.path("submitted_at").asText("");
            if (submitted.isBlank()) return true;
            try {
                if (!Instant.parse(submitted).isBefore(now.minus(window))) return true;
            } catch (java.time.format.DateTimeParseException e) {
                return true;
            }
        }
        return false;
    }

    static boolean canReleaseFilledExitIntent(com.fasterxml.jackson.databind.JsonNode order, double intendedQty) {
        if (order == null || !order.isObject() || !"filled".equals(order.path("status").asText(""))
            || !Double.isFinite(intendedQty) || intendedQty <= 0.0) return false;
        try {
            double filledQty = Double.parseDouble(order.path("filled_qty").asText("NaN"));
            // Excess fills are a reconciliation discrepancy, not proof that
            // the tracked exit can be released and another entry allowed.
            return Double.isFinite(filledQty) && filledQty > 0.0
                && Math.abs(filledQty - intendedQty) <= 0.0000001;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Only a fully unfilled, terminal rejection/cancellation can free a BUY intent. */
    static boolean canReleaseNoFillIntent(com.fasterxml.jackson.databind.JsonNode order) {
        if (order == null || !order.isObject()) return false;
        String status = order.path("status").asText("");
        if (!("rejected".equals(status) || "canceled".equals(status) || "expired".equals(status))) return false;
        try {
            return Double.parseDouble(order.path("filled_qty").asText("NaN")) == 0.0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * An entry is complete when the entire filled quantity was subsequently sold.
     * This complements zero-fill cancellation and allows trading again after a full
     * broker-confirmed round trip, without releasing intent on mere order acceptance.
     * Retain the intent if history is incomplete, malformed, or partially sold.
     */
    static boolean canReleaseSettledIntent(com.fasterxml.jackson.databind.JsonNode buy,
                                           com.fasterxml.jackson.databind.JsonNode history) {
        if (buy == null || !buy.isObject() || history == null || !history.isArray()) return false;
        if (!"buy".equalsIgnoreCase(buy.path("side").asText(""))
                || !"filled".equals(buy.path("status").textValue())) return false;
        double filled;
        Instant buyFilledAt;
        try {
            filled = Double.parseDouble(buy.path("filled_qty").asText("NaN"));
            buyFilledAt = Instant.parse(buy.path("filled_at").asText(""));
        } catch (NumberFormatException | java.time.format.DateTimeParseException e) {
            return false;
        }
        if (!Double.isFinite(filled) || filled <= 0) return false;
        double sold = 0.0;
        for (var order : history) {
            if (!"sell".equalsIgnoreCase(order.path("side").asText("")) ||
                !buy.path("symbol").asText("").equalsIgnoreCase(order.path("symbol").asText(""))) continue;
            if (!"filled".equals(order.path("status").asText(""))) continue;
            try {
                Instant soldAt = Instant.parse(order.path("filled_at").asText(""));
                if (!soldAt.isBefore(buyFilledAt)) {
                    double qty = Double.parseDouble(order.path("filled_qty").asText("NaN"));
                    if (!Double.isFinite(qty) || qty <= 0) return false;
                    sold += qty;
                }
            } catch (NumberFormatException | java.time.format.DateTimeParseException e) {
                return false;
            }
        }
        return sold >= filled - 0.0000001;
    }

    EntryEvaluator(TradingProfile profile, Config config, TradeDatabase database,
                   ResilientBrokerClient client, PortfolioManager portfolio, RiskGate riskGate,
                   PDTProtection pdtProtection, MarketHoursFilter marketHoursFilter,
                   CorrelationCalculator correlationCalculator, SentimentAnalyzer sentimentAnalyzer,
                   SignalPredictor signalPredictor, MarketBreadthAnalyzer marketBreadthAnalyzer,
                   MLEntryScorer mlEntryScorer, VolumeProfileAnalyzer volumeProfileAnalyzer,
                   DoubleSupplier todayPnL, Supplier<Instant> bearishRegimeMarketStart) {
        this.profile = profile;
        this.config = config;
        this.database = database;
        this.client = client;
        this.portfolio = portfolio;
        this.riskGate = riskGate;
        this.pdtProtection = pdtProtection;
        this.marketHoursFilter = marketHoursFilter;
        this.correlationCalculator = correlationCalculator;
        this.sentimentAnalyzer = sentimentAnalyzer;
        this.signalPredictor = signalPredictor;
        this.marketBreadthAnalyzer = marketBreadthAnalyzer;
        this.mlEntryScorer = mlEntryScorer;
        this.volumeProfileAnalyzer = volumeProfileAnalyzer;
        this.todayPnL = todayPnL;
        this.eventDayDetector = new com.trading.ops.EventDayDetector(
            sym -> client.getMarketHistory(sym, 3), sym -> client.getBars(sym, "15Min", 40), config);
        this.bearishRegimeMarketStart = bearishRegimeMarketStart;
    }

    /**
     * Runs the full pre-sizing gate chain for one BUY candidate. Assumes the caller already holds
     * the {@code pendingBuySymbols} claim for {@code symbol} (ProfileManager's race guard).
     *
     * @param scalpOverrides non-null only for a ScalpBuy signal; several gates are exempt for scalp
     *                       entries since ScalpStrategy already applies its own tighter time/price filters.
     */
    /** Uses the configured threshold and requires every held exposure to be represented. */
    static int countRelatedExposures(CorrelationCalculator.PortfolioCorrelation analysis,
                                    String candidate, java.util.List<String> heldSymbols,
                                    double threshold) {
        if (analysis == null || analysis.correlationMatrix() == null || candidate == null
                || heldSymbols == null || !Double.isFinite(threshold) || threshold <= 0 || threshold > 1) {
            throw new IllegalStateException("Correlation exposure coverage unavailable");
        }
        String normalized = candidate.toUpperCase(java.util.Locale.ROOT);
        var row = analysis.correlationMatrix().get(normalized);
        if (row == null) throw new IllegalStateException("Correlation exposure coverage unavailable");
        int related = 0;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String held : heldSymbols) {
            if (held == null || held.isBlank()) {
                throw new IllegalStateException("Correlation exposure coverage unavailable");
            }
            String symbol = held.toUpperCase(java.util.Locale.ROOT);
            if (symbol.equals(normalized) || !seen.add(symbol)) continue;
            Double value = row.get(symbol);
            if (value == null || !Double.isFinite(value) || Math.abs(value) > 1) {
                throw new IllegalStateException("Correlation exposure coverage unavailable");
            }
            if (Math.abs(value) >= threshold) related++;
        }
        return related;
    }

    Result evaluate(String symbol, double currentPrice, double equity, double currentVix,
                     MarketRegime regime, Double[] scalpOverrides, String profilePrefix) {
        Result result = evaluateGates(symbol, currentPrice, equity, currentVix, regime, scalpOverrides, profilePrefix);
        // Only ~8 of the ~19 gates below call blockBuy() themselves; the rest just returned
        // Blocked, so the blocked-entries table and dashboard panel silently missed most
        // rejections (roadmap gap tracked since 2026-08-31). Record any Blocked that a gate did
        // not already record, here, at the single exit point.
        if (result instanceof Blocked blocked) {
            blockBuy(symbol, blocked.reason(), currentPrice, regime, currentVix);
        }
        return result;
    }

    private Result evaluateGates(String symbol, double currentPrice, double equity, double currentVix,
                     MarketRegime regime, Double[] scalpOverrides, String profilePrefix) {

        // ========== CROSS-PROFILE POSITION EXCLUSION ==========
        // If another profile (MAIN vs EXPERIMENTAL) already holds this symbol, skip.
        // Allowing both profiles to hold the same declining symbol doubles concentration risk.
        // Root cause of XLP×2 and XLV×2 losses on July 7, 2026.
        String currentOwner = riskGate.globalHeldSymbols().get(symbol);
        if (currentOwner != null && !currentOwner.equals(profilePrefix)) {
            logger.info("{} {} BUY skipped — already held by {} (cross-profile exclusion)",
                profilePrefix, symbol, currentOwner);
            return new Blocked(EntryBlockCode.CROSS_PROFILE, "already held by " + currentOwner + " (cross-profile exclusion)");
        }

        // ========== ENTRY STAGGER (90-second minimum spacing) ==========
        // Prevents back-to-back entries on correlated symbols that signal simultaneously.
        // When SPY and QQQ both return BUY on the same 20-second cycle, both would be entered
        // within seconds of each other — doubling exposure to the same directional move.
        // The 90-second gate lets the first position breathe before the second can open.
        long nowMs = System.currentTimeMillis();
        if (nowMs - riskGate.lastEntryEpochMs() < RiskGate.MIN_ENTRY_SPACING_MS) {
            long secsLeft = (RiskGate.MIN_ENTRY_SPACING_MS - (nowMs - riskGate.lastEntryEpochMs())) / 1000;
            logger.info("{} {} BUY SKIPPED — entry stagger: {}s until next entry allowed",
                profilePrefix, symbol, secsLeft);
            return new Blocked(EntryBlockCode.SPACING, "entry stagger: " + secsLeft + "s remaining");
        }

        // ========== DAILY LOSS CIRCUIT BREAKER ==========
        if (config.isDailyMaxLossEnabled()) {
            double maxLoss = -Math.abs(equity * config.getDailyMaxLossPercent() / 100.0);
            double todayPnLValue = todayPnL.getAsDouble();
            if (todayPnLValue < maxLoss) {
                logger.warn("{} {} BUY BLOCKED — daily loss limit hit (today=${}, limit={}%)",
                    profilePrefix, symbol,
                    String.format("%.2f", todayPnLValue),
                    String.format("%.1f", config.getDailyMaxLossPercent()));
                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] 🛑 DAILY LOSS LIMIT: no new entries (today=$%.2f)",
                        profile.name(), todayPnLValue),
                    "WARN");
                return new Blocked(EntryBlockCode.DAILY_LOSS, "daily loss limit hit");
            }
        }

        // ========== LOSING POSITION GATE (Fix 5) ==========
        // If any existing position is already down >0.20%, block new entries until it recovers
        // or is closed. Adding capital while a position is losing compounds directional risk —
        // both trades would suffer together if the move against us continues.
        var heldBlock = heldPositionBlock(profilePrefix, symbol);
        if (heldBlock != null) {
            TradingWebSocketHandler.broadcastActivity(
                String.format("[%s] ⛔ %s blocked — %s", profile.name(), symbol, heldBlock.reason()),
                "WARN");
            return heldBlock;
        }

        // ========== DAILY PROFIT TARGET HALT ==========
        // Stop new entries once the day's P&L has hit the daily profit target.
        // Exits (stop-loss, take-profit) still run normally — only new buys are blocked.
        // Prevents giving back a strong day chasing marginal late-session signals.
        if (config.isDailyProfitTargetEnabled() && todayPnL.getAsDouble() >= config.getDailyProfitTarget()) {
            logger.info("{} {} BUY BLOCKED — daily profit target reached (today=+${}, target=${})",
                profilePrefix, symbol,
                String.format("%.2f", todayPnL.getAsDouble()),
                String.format("%.2f", config.getDailyProfitTarget()));
            return new Blocked(EntryBlockCode.DAILY_TARGET, "daily profit target reached");
        }

        // ========== PDT RESERVATION CHECK ==========
        // Reserve the last PDT day-trade slot for protective exits (stop-loss/take-profit).
        // A new buy requires a same-day sell capability — if we're at 2/3 trades, a new
        // buy could use the last slot, then a stop-loss exit gets PDT-blocked.
        // Solution: block all new buys when daytrade_count >= 2.
        int currentDayTrades = pdtProtection.getDayTradeCount();
        riskGate.setStaticDayTradeCount(currentDayTrades); // sync for dashboard, regardless of gate below
        // BUG FIX (2026-09-20): this block used to run unconditionally, ignoring
        // config.isPDTProtectionEnabled() — PDTProtection.canTrade() (the sell-side PDT gate)
        // correctly returns true immediately when disabled, but this entry-side reservation
        // never consulted the same flag. PDT_PROTECTION_ENABLED=false since FINRA abolished the
        // PDT rule effective 2026-06-04 (see config.properties), so this was silently reserving
        // exit slots — and blocking real buy opportunities — for a rule that no longer applies.
        if (config.isPDTProtectionEnabled()) {
            // Reserve 1 PDT slot for exits (worst case: 1 position needs same-day stop-loss exit).
            // Block new buys only when 2 of 3 day trades are already used.
            // pdtReserveThreshold=2: allows buys at 0/3 and 1/3, blocks at 2/3 to keep 1 exit slot.
            // Old threshold=1 was too aggressive: it blocked ALL trading after the first day trade.
            int pdtReserveThreshold = config.getPdtReserveThreshold(); // default 2
            if (currentDayTrades >= pdtReserveThreshold && equity < 25000) {
                logger.warn("{} {} BUY BLOCKED — PDT reservation: {}/{} day trades used, keeping slots for exits",
                    profilePrefix, symbol, currentDayTrades, 3);
                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] ⛔ BUY BLOCKED: %s — PDT slots reserved for exits (%d/3 used)",
                        profile.name(), symbol, currentDayTrades),
                    "WARN"
                );
                return new Blocked(EntryBlockCode.PDT, "PDT reservation: " + currentDayTrades + "/3 day trades used");
            }
        }

        // ========== STOP LOSS COOLDOWN CHECK ==========
        // Prevent immediate re-entry after stop loss (this was causing repeated losses)
        Long cooldownExpiry = riskGate.stopLossCooldowns().get(symbol);
        if (cooldownExpiry != null && System.currentTimeMillis() < cooldownExpiry) {
            long remainingMin = (cooldownExpiry - System.currentTimeMillis()) / 60000;
            logger.info("{} {} on STOP LOSS COOLDOWN - {} more minutes before re-entry allowed",
                profilePrefix, symbol, remainingMin);
            TradingWebSocketHandler.broadcastActivity(
                String.format("[%s] ⏳ %s cooldown: %d min remaining after stop loss",
                    profile.name(), symbol, remainingMin),
                "INFO"
            );
            return new Blocked(EntryBlockCode.STOP_COOLDOWN, "stop loss cooldown: " + remainingMin + " min remaining");
        }

        // ========== PER-SYMBOL POST-LOSS COOLDOWN (Tier 1.1) ==========
        // Distinct from the legacy minute-scale cooldown above: this is a 24h–72h block
        // applied after losses on the *same* symbol, escalating after consecutive losses.
        // Aimed at the TLT-loses-4x pattern. Other symbols keep trading.
        if (config.isPerSymbolCooldownEnabled() && riskGate.postLossCooldown() != null) {
            long now = System.currentTimeMillis();
            if (riskGate.postLossCooldown().isInCooldown(symbol, now)) {
                long remHours = riskGate.postLossCooldown().remainingMs(symbol, now) / (60L * 60 * 1000);
                int losses = riskGate.postLossCooldown().getConsecutiveLosses(symbol);
                String reason = String.format("post-loss cooldown: %dh remaining (%d consec losses)", remHours, losses);
                blockBuy(symbol, reason, currentPrice, regime, currentVix);
                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] ⛔ %s post-loss cooldown: %dh left (%d consec losses)",
                        profile.name(), symbol, remHours, losses),
                    "WARN");
                return new Blocked(EntryBlockCode.LOSS_COOLDOWN, reason);
            }
        }

        // ========== NO-TRADE OPEN WINDOW (Tier 3.9) ==========
        // Block fresh entries during the noisy first N minutes of the regular session.
        // Exception: ScalpBuy signals are generated by ScalpStrategy which has its OWN time window
        // (9:45–11:30 AM) with VWAP, RSI-cross, and volume filters — those already handle the
        // opening noise better than a blanket time block. Blocking scalp with a 45-min window
        // loses its entire 9:45–10:15 morning window which is often the best momentum period.
        if (config.isNoTradeOpenWindowEnabled()
                && !(scalpOverrides != null)  // scalpOverrides non-null only during ScalpBuy execution
                && marketHoursFilter.isInOpeningWindow(config.getNoTradeOpenWindowMinutes())) {
            String reason = "opening-window block: first " + config.getNoTradeOpenWindowMinutes() + "min";
            blockBuy(symbol, reason, currentPrice, regime, currentVix);
            TradingWebSocketHandler.broadcastActivity(
                String.format("[%s] ⛔ %s blocked: first %d min after open",
                    profile.name(), symbol, config.getNoTradeOpenWindowMinutes()),
                "INFO");
            return new Blocked(EntryBlockCode.OPEN_WINDOW, reason);
        }

        // ========== MAIN STRATEGY EOD CUTOFF ==========
        // Main strategy targets 1.5% TP and needs 3-4 hours to mature in a WEAK_BULL grind.
        // Entries within 2 hours of EOD cannot hit 1.5% before forced exit — they produce
        // flat or small losses. Scalp is exempt: 0.7% TP is achievable in minutes and its
        // window (14:00–15:00) falls inside this 2-hour block.
        // Root: Aug 3 2026, bug cascade delayed entries to 14:10 — MSFT/XOP closed at -0.02%/-0.46%.
        if (scalpOverrides == null && config.isEodExitEnabled()) {
            try {
                var eodTime = java.time.LocalTime.parse(config.getEodExitTime());
                var mainCutoff = eodTime.minusMinutes(config.getMainEodEntryCutoffMinutes());
                var nowET = java.time.ZonedDateTime.now(java.time.ZoneId.of("America/New_York")).toLocalTime();
                if (!nowET.isBefore(mainCutoff)) {
                    logger.info("{} {}: BUY BLOCKED — within {}min of EOD (main strategy needs 3+ hrs for 1.5% TP)",
                        profilePrefix, symbol, config.getMainEodEntryCutoffMinutes());
                    return new Blocked(EntryBlockCode.CLOSE_WINDOW, "within " + config.getMainEodEntryCutoffMinutes() + "min of EOD");
                }
            } catch (Exception e) {
                logger.warn("{} {}: Could not parse EOD time for main-entry cutoff: {}", profilePrefix, symbol, e.getMessage());
            }
        }

        // ========== VIX MINIMUM ENTRY GATE ==========
        // Only block at extreme complacency (VIX < 10.0). VIX-scaled TP/SL already adjusts
        // targets to match the prevailing range — the gate exists only as an absolute safety floor.
        if (scalpOverrides == null && config.isVixEntryGateEnabled()
                && currentVix > 0 && currentVix < config.getVixEntryMinimum()) {
            logger.info("{} {}: BUY BLOCKED — VIX {} below minimum {} (TP {}% unreachable in current range)",
                profilePrefix, symbol,
                String.format("%.1f", currentVix), String.format("%.1f", config.getVixEntryMinimum()),
                String.format("%.2f", config.getVixScaledTakeProfit(currentVix)));
            return new Blocked(EntryBlockCode.VIX, "VIX " + currentVix + " below minimum " + config.getVixEntryMinimum());
        }

        // ========== LUNCH BLACKOUT / POWER HOURS GATE ==========
        // Core dead zone (configurable, currently 12:00-13:30 ET) blocks new swing entries.
        // Scalp is exempt — its own time window already handles this via ScalpStrategy.
        if (scalpOverrides == null && config.isLunchBlackoutEnabled()) {
            try {
                var nowET = java.time.ZonedDateTime.now(java.time.ZoneId.of("America/New_York")).toLocalTime();
                var lunchStart = java.time.LocalTime.parse(config.getLunchBlackoutStart());
                var lunchEnd = java.time.LocalTime.parse(config.getLunchBlackoutEnd());
                if (!nowET.isBefore(lunchStart) && nowET.isBefore(lunchEnd)) {
                    logger.info("{} {}: BUY BLOCKED — lunch blackout ({}-{} ET, low-movement period)",
                        profilePrefix, symbol, lunchStart, lunchEnd);
                    return new Blocked(EntryBlockCode.LUNCH, "lunch blackout " + lunchStart + "-" + lunchEnd + " ET");
                }
            } catch (Exception e) {
                logger.debug("{} Lunch blackout parse error: {}", profilePrefix, e.getMessage());
            }
        }

        // ========== INVERSE ETF / BEARISH ENTRY GUARD (Tier 3.11) ==========
        // Buying inverse ETFs (SQQQ, SH, PSQ, RWM, DOG) is only valid when market
        // conditions genuinely confirm a bear market.  Two gates:
        //
        //   1. VIX gate: real bear markets have elevated VIX (≥ BEAR_ENTRY_VIX_MINIMUM,
        //      default 20).  Low VIX + downtrend = sector rotation / consolidation, not a
        //      confirmed crash.  The regime can briefly call STRONG_BEAR on stale overnight
        //      daily-bar breadth data even when VIX is calm — this gate catches that.
        //
        //   2. Persistence gate: the bearish regime must have been active during market
        //      hours for at least BEAR_ENTRY_PERSISTENCE_MINUTES (default 30 min) before
        //      the first inverse ETF entry is allowed.  This prevents the bot from acting
        //      on a regime flip that appeared at market open from overnight stale data and
        //      then immediately reverses once fresh intraday bars arrive.
        if (profile.bearishSymbols().contains(symbol)
                && (regime == MarketRegime.STRONG_BEAR || regime == MarketRegime.WEAK_BEAR)) {
            // Gate 1: VIX must be elevated — applies to STRONG_BEAR only.
            // STRONG_BEAR can fire from stale overnight breadth data even when VIX is calm.
            // Requiring VIX ≥ BEAR_ENTRY_VIX_MINIMUM guards against false inverse ETF entries.
            // WEAK_BEAR with low VIX is a genuine mild decline (breadth < 50%, trend WEAK_DOWN)
            // — no panic VIX required to profit from it with inverse ETFs (Jul 21 2026).
            if (regime == MarketRegime.STRONG_BEAR) {
                double bearVixMin = config.getBearEntryVixMinimum();
                if (currentVix < bearVixMin) {
                    String reason = String.format(
                        "inverse ETF blocked — VIX %.1f < BEAR_ENTRY_VIX_MINIMUM %.1f (STRONG_BEAR requires panic VIX)",
                        currentVix, bearVixMin);
                    blockBuy(symbol, reason, currentPrice, regime, currentVix);
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] ⛔ %s blocked: VIX %.1f too low for STRONG_BEAR entry (min %.0f)",
                            profile.name(), symbol, currentVix, bearVixMin),
                        "WARN");
                    return new Blocked(EntryBlockCode.BEAR_VIX, reason);
                }
            }
            // Gate 2: regime persistence during market hours (applies to both STRONG_BEAR and WEAK_BEAR)
            long persistenceMs = config.getBearEntryPersistenceMinutes() * 60_000L;
            Instant regimeStart = bearishRegimeMarketStart.get();
            long elapsedMs = regimeStart != null
                ? java.time.Duration.between(regimeStart, Instant.now()).toMillis()
                : 0L;
            if (elapsedMs < persistenceMs) {
                long remainingMin = (persistenceMs - elapsedMs) / 60_000L + 1;
                String reason = String.format(
                    "inverse ETF blocked — bearish regime persistence %dmin < required %dmin (%d min remaining)",
                    elapsedMs / 60_000L, config.getBearEntryPersistenceMinutes(), remainingMin);
                blockBuy(symbol, reason, currentPrice, regime, currentVix);
                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] ⛔ %s blocked: bearish regime not yet confirmed (%d min remaining)",
                        profile.name(), symbol, remainingMin),
                    "INFO");
                return new Blocked(EntryBlockCode.BEAR_PERSISTENCE, reason);
            }
        }

        // ========== EARNINGS BLACKOUT (Tier 2.5) ==========
        // Avoid entering positions within ±N hours of an earnings announcement.
        // Earnings days are gap-risk events and our backtests show negative EV around them.
        if (config.isEarningsBlackoutEnabled() && riskGate.earningsCalendar() != null) {
            try {
                var calendar = riskGate.earningsCalendar();
                var earnings = calendar.assess(
                    symbol,
                    Instant.now(),
                    config.getEarningsBlackoutHoursBefore(),
                    config.getEarningsBlackoutHoursAfter());
                if (earnings.blackout() == com.trading.earnings.EarningsCalendarService.BlackoutStatus.UNKNOWN
                        && calendar.blocksUnknownEntries()) {
                    String reason = "earnings calendar coverage unknown: " + earnings.coverage();
                    blockBuy(symbol, reason, currentPrice, regime, currentVix);
                    return new Blocked(EntryBlockCode.EARNINGS_UNKNOWN, reason);
                }
                if (earnings.blackout() == com.trading.earnings.EarningsCalendarService.BlackoutStatus.BLACKOUT) {
                    String reason = String.format("earnings blackout: ±%d/±%dh window",
                        config.getEarningsBlackoutHoursBefore(),
                        config.getEarningsBlackoutHoursAfter());
                    blockBuy(symbol, reason, currentPrice, regime, currentVix);
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] ⛔ %s earnings blackout active", profile.name(), symbol),
                        "WARN");
                    return new Blocked(EntryBlockCode.EARNINGS, reason);
                }
            } catch (Exception e) {
                logger.debug("{} Earnings check failed for {}: {}", profilePrefix, symbol, e.getMessage());
            }
        }

        // ========== PRICE IMPROVEMENT CHECK ==========
        // After a loss exit, only re-enter if price has dropped at least 1% from exit price.
        // Prevents buying back at the same price you just sold at a loss.
        // NOT applied when current price is ABOVE exit price: the stock recovered after the stop —
        // that is a valid re-entry (AMD stopped at $486, recovered to $492 with 90% MTF BUY =
        // post-earnings bounce continuing upward, not re-entering into the same weakness).
        Double lastExit = riskGate.lastExitPrices().get(symbol);
        if (lastExit != null) {
            double improvementPercent = ((lastExit - currentPrice) / lastExit) * 100.0;
            boolean priceAboveExit = currentPrice > lastExit;
            if (priceAboveExit) {
                // Stock recovered above exit — clear the gate and allow re-entry
                logger.info("{} {} price ${} above last exit ${} — stop was at a low, allowing re-entry",
                    profilePrefix, symbol, String.format("%.2f", currentPrice), String.format("%.2f", lastExit));
                riskGate.lastExitPrices().remove(symbol);
            } else if (improvementPercent < RiskGate.MIN_PRICE_IMPROVEMENT_PERCENT) {
                riskGate.blockedBuys().put(symbol, String.format("waiting for price: need %.1f%% below $%.2f exit", RiskGate.MIN_PRICE_IMPROVEMENT_PERCENT, lastExit));
                logger.info("{} {} PRICE IMPROVEMENT CHECK FAILED - last exit=${}, now=${}, need {}% drop but only {}%",
                    profilePrefix, symbol, String.format("%.2f", lastExit), String.format("%.2f", currentPrice),
                    String.format("%.1f", RiskGate.MIN_PRICE_IMPROVEMENT_PERCENT), String.format("%.2f", improvementPercent));
                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] ⏳ %s waiting for better price: need %.1f%% below $%.2f exit",
                        profile.name(), symbol, RiskGate.MIN_PRICE_IMPROVEMENT_PERCENT, lastExit),
                    "INFO"
                );
                return new Blocked(EntryBlockCode.REENTRY_PRICE, "waiting for price improvement below last exit $" + lastExit);
            } else {
                // Price has dropped enough below exit — clear gate and allow entry
                logger.info("{} {} PRICE IMPROVED {}% below last exit ${} — allowing re-entry",
                    profilePrefix, symbol, String.format("%.2f", improvementPercent), String.format("%.2f", lastExit));
                riskGate.blockedBuys().remove(symbol);
                riskGate.lastExitPrices().remove(symbol);
            }
        }

        // ========== GAP-DOWN PROTECTION ==========
        // Prevent buying into a stock that is drifting lower from yesterday's close.
        // Applies to gaps between 1-5%: these signal stale BUY data from daily bars + active selling.
        // Gaps >5% are earnings/news resets to a new equilibrium — MTF signal already accounts for
        // post-gap price action, so let it through (AMD -7.3% post-earnings Aug 5 2026 blocked at
        // 1% threshold even with 92% MTF BUY — was a valid post-earnings recovery entry).
        // Stop-loss is anchored to entry price (not yesterday's close), so large gaps don't shrink
        // the stop margin — the gap-down block only makes sense for slow intraday drifts.
        try {
            var recentBars = client.getMarketHistory(symbol, 2);
            if (recentBars.size() >= 2) {
                // Use the MOST RECENT completed bar (last in list = yesterday's close).
                // Bug was: get(0) = older bar (e.g. Thursday), not yesterday (Friday).
                // If stock rallied Friday then gaps down Monday, old code missed the gap.
                double prevClose = recentBars.get(recentBars.size() - 1).close();
                double gapDownPct = (prevClose - currentPrice) / prevClose * 100.0;
                double gapDownThreshold = profile.stopLossPercent();
                // Only block moderate gaps (1-5%) — earnings/news gaps >5% are handled by MTF
                boolean isEarningsGap = gapDownPct > 5.0;
                if (gapDownPct >= gapDownThreshold && !isEarningsGap) {
                    String reason = String.format("gap-down %.1f%% from $%.2f", gapDownPct, prevClose);
                    blockBuy(symbol, reason, currentPrice, regime, currentVix);
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] ⛔ BUY BLOCKED: %s gap-down %.1f%% from $%.2f",
                            profile.name(), symbol, gapDownPct, prevClose),
                        "WARN"
                    );
                    return new Blocked(EntryBlockCode.GAP_DOWN, reason);
                } else {
                    if (isEarningsGap && gapDownPct >= gapDownThreshold) {
                        logger.info("{} {} gap-down {}% — earnings/news gap, allowing MTF to decide",
                            profilePrefix, symbol, String.format("%.1f", gapDownPct));
                    }
                    riskGate.blockedBuys().remove(symbol); // gap resolved — clear block
                }
            }
        } catch (Exception e) {
            logger.debug("{} Could not check gap-down for {}: {}", profilePrefix, symbol, e.getMessage());
        }

        // ========== INTRADAY TREND CHECK ==========
        // Strategy BUY signals are based on yesterday's daily closes. If the stock is
        // actively falling in the current session, the signal is stale and entry is risky.
        // Check: last completed hourly bar must not show a decline of ≥0.3%, AND
        //        current price must not be more than 0.2% below the previous hour close.
        try {
            var NY = java.time.ZoneId.of("America/New_York");
            var sessionStart = java.time.LocalDate.now(NY).atTime(9, 30).atZone(NY).toInstant();
            var intradayBars = client.getBars(symbol, "1Hour", 8).stream()
                .filter(b -> !b.timestamp().isBefore(sessionStart))
                .toList();
            if (intradayBars.size() >= 2) {
                double lastHourClose = intradayBars.get(intradayBars.size() - 1).close();
                double prevHourClose = intradayBars.get(intradayBars.size() - 2).close();
                double hourlyDeclinePct = (prevHourClose - lastHourClose) / prevHourClose * 100.0;
                double currentVsPrevHour = (prevHourClose - currentPrice) / prevHourClose * 100.0;
                // Block only if BOTH last hour was red AND current price is still below it
                if (hourlyDeclinePct >= 0.3 && currentVsPrevHour >= 0.2) {
                    String reason = String.format("intraday downtrend: last hour -%.1f%%, now -%.1f%% from prev hour",
                        hourlyDeclinePct, currentVsPrevHour);
                    blockBuy(symbol, reason, currentPrice, regime, currentVix);
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] ⛔ BUY BLOCKED: %s %s", profile.name(), symbol, reason),
                        "WARN"
                    );
                    return new Blocked(EntryBlockCode.DOWNTREND, reason);
                }

                // Falling-knife filter: catches "dead cat bounce" entries where a 1-hour bounce
                // fires a MACD signal but the stock is still deep in a session downtrend.
                // NVDA example (Aug 10 2026): high=$222, re-entered at $218 (-1.8%) after 3h cooldown.
                // Exempt scalp — ScalpStrategy already requires price > VWAP as its own intraday filter.
                if (scalpOverrides == null) {
                    double sessionHigh = intradayBars.stream().mapToDouble(b -> b.high()).max().orElse(0.0);
                    double sessionOpen = intradayBars.get(0).open();
                    if (sessionHigh > 0 && sessionOpen > 0) {
                        double pctBelowHigh = (sessionHigh - currentPrice) / sessionHigh * 100.0;
                        double pctVsOpen    = (currentPrice - sessionOpen) / sessionOpen * 100.0;
                        if (pctBelowHigh >= 1.5 && pctVsOpen < -0.5) {
                            String reason = String.format(
                                "falling knife: $%.2f is %.1f%% below session high $%.2f and %.1f%% below open $%.2f",
                                currentPrice, pctBelowHigh, sessionHigh, -pctVsOpen, sessionOpen);
                            blockBuy(symbol, reason, currentPrice, regime, currentVix);
                            TradingWebSocketHandler.broadcastActivity(
                                String.format("[%s] ⛔ BUY BLOCKED: %s %s", profile.name(), symbol, reason),
                                "WARN");
                            return new Blocked(EntryBlockCode.FALLING_PRICE, reason);
                        }
                    }
                }
            }
        } catch (Exception e) {
            logger.debug("{} Could not check intraday trend for {}: {}", profilePrefix, symbol, e.getMessage());
        }

        // ========== POSITION LIMIT CHECK ==========
        // Check position limit BEFORE calculating position size or running AI.
        // effectiveMaxPositions is getMaxPositionsAtOnce() unless VIX_POSITION_SCALING_ENABLED
        // and VIX is high, in which case it's reduced (never raised) -- see Config.getEffectiveMaxPositions.
        int effectiveMaxPositions = config.getEffectiveMaxPositions(currentVix);
        if (portfolio.getActivePositionCount() >= effectiveMaxPositions) {
            logger.warn("{} ⚠️ Max positions reached ({}/{}{}), skipping new entry for {}",
                profilePrefix,
                portfolio.getActivePositionCount(),
                effectiveMaxPositions,
                effectiveMaxPositions < config.getMaxPositionsAtOnce()
                    ? String.format(", VIX-reduced from %d at VIX=%.1f", config.getMaxPositionsAtOnce(), currentVix)
                    : "",
                symbol);

            TradingWebSocketHandler.broadcastActivity(
                String.format("[%s] ⚠️ SKIPPED: %s (max %d positions reached)",
                    profile.name(), symbol, effectiveMaxPositions),
                "WARN"
            );
            return new Blocked(EntryBlockCode.MAX_POSITIONS, "max positions reached");
        }

        // ========== CORRELATION / CONCENTRATION CAP (Tier 2.4) ==========
        // Block entry if we'd exceed N concurrent positions whose pairwise correlation
        // is above {threshold}. A loss event in correlated names compounds (SPY+QQQ+VTI
        // all dump together), so cap concentration rather than relying on diversification.
        if (config.isCorrelationCapEnabled() && portfolio.getActivePositionCount() > 0) {
            try {
                java.util.List<String> openSymbols = new java.util.ArrayList<>(portfolio.getActiveStoredSymbols());
                if (!openSymbols.contains(symbol)) {
                    java.util.List<String> probe = new java.util.ArrayList<>(openSymbols);
                    probe.add(symbol);
                    var analysis = correlationCalculator.analyzePortfolio(probe);
                    double thr = config.getCorrelationCapThreshold();
                    int maxConc = config.getCorrelationCapMaxConcurrent();
                    int relatedHits = countRelatedExposures(analysis, symbol, openSymbols, thr);
                    if (relatedHits >= maxConc) {
                        String reason = String.format("correlation cap: %d existing positions ≥%.2f corr (max %d)",
                            relatedHits, thr, maxConc);
                        blockBuy(symbol, reason, currentPrice, regime, currentVix);
                        TradingWebSocketHandler.broadcastActivity(
                            String.format("[%s] ⛔ %s correlation cap: %d ≥%.2f (max %d)",
                                profile.name(), symbol, relatedHits, thr, maxConc),
                            "WARN");
                        return new Blocked(EntryBlockCode.CORRELATION, reason);
                    }
                }
            } catch (Exception e) {
                // The concentration risk cap must not silently disappear when
                // historical market data / correlation calculation is unavailable.
                logger.error("{} Correlation exposure is UNKNOWN for {}; blocking new BUY",
                    profilePrefix, symbol, e);
                return new Blocked(EntryBlockCode.CORRELATION_UNKNOWN, "portfolio correlation risk unavailable");
            }
        }

        // Reconcile any durable BUY intent from a previous cycle or process.
        // A submission timeout must never be mistaken for a rejected order.
        try {
            var intent = database.getBrokerEntryIntent("alpaca", symbol);
            if (intent != null) {
                var order = client.getOrderByClientOrderId(intent.clientOrderId());
                var brokerPositions = client.getPositions();
                var openOrders = client.getOpenOrders(symbol);
                if (brokerPositions == null || openOrders == null || !openOrders.isArray()
                    || !openOrders.isEmpty() || brokerPositions.stream()
                        .anyMatch(p -> symbol.equalsIgnoreCase(p.symbol()) && p.quantity() != 0.0)) {
                    return new Blocked(EntryBlockCode.INTENT, "cannot safely clear broker entry intent");
                }
                if (TerminalPartialSettlement.requiresExactPartialProof(order)) {
                    if (!TerminalPartialSettlement.resolve(database, client, intent, null)) {
                        return new Blocked(EntryBlockCode.INTENT, "unresolved terminal partial entry intent");
                    }
                } else {
                    if (!canReleaseNoFillIntent(order)) {
                        var orderHistory = client.getOrderHistory(symbol, 50);
                        if ((intent.intendedQty() > 0
                                && !TerminalPartialSettlement.matchesFullQuantity(order, intent.intendedQty()))
                                || !canReleaseSettledIntent(order, orderHistory)) {
                            return new Blocked(EntryBlockCode.INTENT, "unresolved broker entry intent " + intent.clientOrderId());
                        }
                    }
                    database.releaseBrokerEntryIntent(intent.broker(), symbol, intent.clientOrderId());
                }
            }
        } catch (Exception e) {
            logger.error("{} {}: unresolved broker entry intent; blocking BUY", profilePrefix, symbol, e);
            return new Blocked(EntryBlockCode.INTENT_UNKNOWN, "broker intent reconciliation unavailable");
        }

        // A completed SELL is not itself proof that the account is flat.
        // Keep the durable SELL intent locked until Alpaca reports both a fully
        // filled exit and no remaining position or pending order on that symbol.
        try {
            var exitIntent = database.getBrokerExitIntent("alpaca", symbol);
            if (exitIntent != null) {
                var priorExit = client.getOrderByClientOrderId(exitIntent.clientOrderId());
                var livePositions = client.getPositions();
                var liveOrders = client.getOpenOrders(symbol);
                if (!canReleaseFilledExitIntent(priorExit, exitIntent.quantity())
                    || livePositions == null || liveOrders == null || !liveOrders.isArray()
                    || !liveOrders.isEmpty() || livePositions.stream()
                        .anyMatch(p -> symbol.equalsIgnoreCase(p.symbol()) && p.quantity() != 0.0)) {
                    return new Blocked(EntryBlockCode.SELL_RECONCILIATION, "SELL reconciliation incomplete; new BUY blocked");
                }
                database.releaseBrokerExitIntent("alpaca", symbol, exitIntent.clientOrderId());
            }
        } catch (Exception e) {
            logger.error("{} {}: SELL state unknown, refusing BUY", profilePrefix, symbol, e);
            return new Blocked(EntryBlockCode.SELL_RECONCILIATION, "SELL reconciliation unavailable");
        }

        // ========== BROKER-AUTHORITATIVE ENTRY SAFETY ==========
        // Never cancel an open order and buy again in the same cycle. A cancel request
        // is asynchronous and can race with a fill. Broker reconciliation must establish
        // terminal state before a replacement submission is considered.
        try {
            var positions = client.getPositions();
            if (positions == null) {
                return new Blocked(EntryBlockCode.POSITIONS_UNKNOWN, "broker positions unavailable");
            }
            if (positions.stream().anyMatch(p -> symbol.equalsIgnoreCase(p.symbol()) && p.quantity() > 0.0)) {
                return new Blocked(EntryBlockCode.ALREADY_HELD, "broker already holds position");
            }

            // Do not add new exposure while existing positions lack verified
            // broker-native stop coverage. A configured stop price in the database
            // is not evidence that a protective order exists at Alpaca.
            for (var held : positions) {
                if (held.quantity() <= 0.0) continue;
                var protectiveOrders = client.getOpenOrders(held.symbol());
                if (!com.trading.monitoring.PositionProtectionAuditor.hasSufficientBrokerStop(
                        protectiveOrders, held.symbol(), held.quantity())) {
                    logger.error("{} Blocking new BUY {}: {} quantity {} has no verified broker-side stop",
                        profilePrefix, symbol, held.symbol(), held.quantity());
                    return new Blocked(EntryBlockCode.STOP_UNVERIFIED, "existing position lacks verified broker stop");
                }
            }

            var pendingOrders = client.getOpenOrders(symbol);
            if (pendingOrders == null || !pendingOrders.isArray()) {
                return new Blocked(EntryBlockCode.ORDERS_UNKNOWN, "broker open-order response invalid");
            }
            if (!pendingOrders.isEmpty()) {
                return new Blocked(EntryBlockCode.OPEN_ORDER, "broker has open order; await terminal status");
            }

            // Recent accepted orders can be absent from the open-order list while the
            // position endpoint still lags a fill or cancellation. Block re-entry for a
            // conservative window, including after process restart.
            var recentOrders = client.getOrderHistory(symbol, 50);
            if (recentOrders == null || !recentOrders.isArray()) {
                return new Blocked(EntryBlockCode.HISTORY_UNKNOWN, "broker order history unavailable");
            }
            if (hasRecentBuy(recentOrders, symbol, Instant.now(), java.time.Duration.ofMinutes(30))) {
                return new Blocked(EntryBlockCode.RECENT_BUY, "recent BUY requires reconciliation before re-entry");
            }
        } catch (Exception e) {
            logger.error("{} Blocking BUY for {}: broker state cannot be verified", profilePrefix, symbol, e);
            return new Blocked(EntryBlockCode.BROKER_UNKNOWN, "broker state unavailable");
        }

        // ========== EVENT-DAY (EARNINGS-GAP) GATE — single stocks ==========
        // The earnings calendar is inert (placeholder API key), so detect the event from price instead:
        // a >=3% open gap vs the prior close. See EventDayDetector for the full rationale.
        var eventReason = eventDayDetector.eventReason(symbol);
        if (eventReason.isPresent()) {
            logger.info("{} {}: ❌ EVENT-DAY GATE — {}", profilePrefix, symbol, eventReason.get());
            return new Blocked(EntryBlockCode.EVENT_DAY, eventReason.get());
        }

        // ========== AI COMPONENT 1: SENTIMENT ANALYSIS ==========
        if (sentimentAnalyzer != null) {
            try {
                boolean isBullish = true; // handleBuy is always a long (bullish) entry
                double sentimentScore = sentimentAnalyzer.getSentimentScore(symbol);

                // Record sentiment for dashboard
                com.trading.ai.AIMetricsTracker.getInstance().recordSentiment(symbol, sentimentScore);

                if (!sentimentAnalyzer.isSentimentPositive(symbol, isBullish)) {
                    // Score source depends on config: real ML sentiment (Alpha Vantage/FinGPT) if
                    // enabled, otherwise a keyword-count fallback over real Alpaca news headlines —
                    // see SentimentAnalyzer's class Javadoc. Both are currently disabled
                    // (ALPHA_VANTAGE_ENABLED/FINGPT_ENABLED=false), so this is keyword-based today.
                    logger.info("{} {}: ❌ AI FILTER - Negative sentiment, skipping trade",
                        profilePrefix, symbol);
                    com.trading.ai.AIMetricsTracker.getInstance().incrementTradesFiltered();
                    return new Blocked(EntryBlockCode.SENTIMENT, "negative sentiment");
                }
                logger.debug("{} {}: ✅ Sentiment check passed", profilePrefix, symbol);
            } catch (Exception e) {
                logger.warn("{} {}: Sentiment analysis failed, continuing: {}",
                    profilePrefix, symbol, e.getMessage());
            }
        }

        // ========== PHASE 3: ECONOMIC CALENDAR BLACKOUT ==========
        // On FOMC/CPI/PCE/NFP release days, macro surprise risk dwarfs any technical signal.
        // Block all new entries; existing positions can run to their natural SL/TP.
        if (config.isEconomicCalendarBlackoutEnabled()) {
            var blackoutDates = config.getEconomicBlackoutDates();
            var today = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York"));
            if (blackoutDates.contains(today)) {
                logger.info("{} {}: ❌ ECONOMIC BLACKOUT — macro event day ({}), no new entries",
                    profilePrefix, symbol, today);
                return new Blocked(EntryBlockCode.ECONOMIC_CALENDAR, "economic calendar blackout");
            }
        }

        // ========== PHASE 3: MARKET BREADTH FILTER ==========
        // Skip when regime is RANGE_BOUND at low VIX — the regime detector already
        // overrode low breadth (e.g. VIX < 14 → RANGE_BOUND) meaning it determined
        // this is sector rotation, not a broad decline. Blocking on breadth here would
        // double-count the same concern and produce 0 trades all day (observed Jul 27 2026).
        boolean skipBreadthFilter = (regime == MarketRegime.RANGE_BOUND && currentVix < 15.0);
        if (!skipBreadthFilter && !marketBreadthAnalyzer.isMarketHealthy()) {
            logger.info("{} {}: ❌ PHASE 3 FILTER - Market breadth too low, skipping trade",
                profilePrefix, symbol);
            return new Blocked(EntryBlockCode.BREADTH, "market breadth too low");
        }

        // Broadcast market breadth to UI
        double breadth = marketBreadthAnalyzer.getCurrentBreadth();
        TradingWebSocketHandler.broadcastPhase3Event(
            "PHASE3_MARKET_BREADTH",
            String.format("{\"breadth\":%.2f}", breadth)
        );

        // ========== PHASE 3: ROLLING-EXPECTANCY SYMBOL GATE ==========
        // Blocks a symbol that is LOSING MONEY in this regime lately: >= WINRATE_GATE_MIN_TRADES closed trades
        // inside the last WINRATE_GATE_WINDOW_DAYS (max WINRATE_GATE_WINDOW_TRADES most recent), win rate below
        // WINRATE_GATE_MAX_WIN_RATE AND negative average return. Replaces the old all-time "<35% over >=5
        // trades" ban, which (a) ignored payoff size, so a 33% win rate with 2:1 winners was banned, and
        // (b) could never lift: a banned symbol stops trading, so its all-time stats never changed. Old trades
        // now age out of the window, so a blocked symbol gets a fresh look on its own.
        if (regime != null) {
            String regimeName = regime.name();
            var w = database.getRecentSymbolStats(symbol, regimeName,
                config.getWinRateGateWindowDays(), config.getWinRateGateWindowTrades());
            if (w != null && w.trades() >= config.getWinRateGateMinTrades()) {
                boolean lowWinRateBlock = w.winRate() < config.getWinRateGateMaxWinRate() && w.avgReturnPct() < 0;
                // Pure-expectancy criterion (2026-11-20) -- catches a symbol with a FINE win rate
                // that still loses money on average, which lowWinRateBlock structurally cannot.
                boolean expectancyBlock = config.isExpectancyGateEnabled()
                    && w.avgReturnPct() < config.getExpectancyGateMinAvgReturnPct();
                if (lowWinRateBlock || expectancyBlock) {
                    String reason = lowWinRateBlock ? "low win rate in " + regimeName : "negative expectancy in " + regimeName;
                    logger.warn("{} {}: ❌ EXPECTANCY GATE ({}) — {}% win rate, {}% avg return over last {} {} trades ({}d window), blocking entry",
                        profilePrefix, symbol, lowWinRateBlock ? "low win rate" : "pure expectancy",
                        String.format("%.0f", w.winRate() * 100), String.format("%.2f", w.avgReturnPct()),
                        w.trades(), regimeName, config.getWinRateGateWindowDays());
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] ⚠️ %s blocked — losing in %s (%.0f%% wins, %.2f%% avg over %d trades)",
                            profile.name(), symbol, regimeName, w.winRate() * 100, w.avgReturnPct(), w.trades()),
                        "WARNING"
                    );
                    return new Blocked(lowWinRateBlock ? EntryBlockCode.WIN_RATE : EntryBlockCode.EXPECTANCY, reason);
                }
            }
        }

        // ========== PHASE 3: ML ENTRY SCORING ==========
        if (config.isMLEntryScoringEnabled()) {
            try {
                // Get recent bars for ML analysis
                var bars = client.getBars(symbol, "15Min", 50);
                double mlScore = mlEntryScorer.scoreEntry(symbol, currentPrice, bars);

                if (!mlEntryScorer.meetsThreshold(mlScore)) {
                    logger.info("{} {}: ❌ PHASE 3 FILTER - ML score too low: {} (min: {}), skipping",
                        profilePrefix, symbol, String.format("%.1f", mlScore), String.format("%.1f", config.getMLMinScore()));
                    return new Blocked(EntryBlockCode.ML_SCORE, "ML score too low: " + mlScore);
                }

                logger.info("{} {}: ✅ PHASE 3 - ML score: {} (passed)",
                    profilePrefix, symbol, String.format("%.1f", mlScore));

                // Broadcast ML score to UI
                TradingWebSocketHandler.broadcastPhase3Event(
                    "PHASE3_ML_SCORE",
                    String.format("{\"symbol\":\"%s\",\"score\":%.1f}", symbol, mlScore)
                );

            } catch (Exception e) {
                logger.warn("{} {}: ML scoring failed, continuing: {}",
                    profilePrefix, symbol, e.getMessage());
            }
        }

        // ========== PHASE 3: VOLUME PROFILE CHECK ==========
        // Skip in RANGE_BOUND — the filter looks for price at a high-volume node (support/resistance),
        // which makes sense for trend entries but not for mean reversion or MACD in sideways markets.
        // In RANGE_BOUND the strategies themselves already gate on RSI and Bollinger bands.
        // At VIX < 15 intraday gaps also push price >1.5% from opening nodes, causing false blocks.
        boolean skipVolumeProfile = (regime == MarketRegime.RANGE_BOUND);
        if (!skipVolumeProfile && config.isVolumeProfileEnabled()) {
            try {
                var bars = client.getBars(symbol, "15Min", 50);
                if (!volumeProfileAnalyzer.isGoodEntryPrice(symbol, currentPrice, bars)) {
                    logger.info("{} {}: ❌ PHASE 3 FILTER - Price not near volume support, skipping",
                        profilePrefix, symbol);
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] ⛔ %s skipped: price not at volume support", profile.name(), symbol),
                        "INFO"
                    );
                    return new Blocked(EntryBlockCode.VOLUME, "price not at volume support");
                }
            } catch (Exception e) {
                logger.debug("{} {}: Volume profile check failed: {}",
                    profilePrefix, symbol, e.getMessage());
            }
        }

        // ========== AI COMPONENT 2: ML PREDICTION ==========
        if (signalPredictor != null) {
            try {
                var now = LocalDateTime.now();
                var tradeStats = database.getTradeStatistics();
                double recentWinRate = tradeStats.totalTrades() > 5 ? tradeStats.winRate() : 0.55; // min 6 trades before trusting stats
                // BUG FIX (2026-09-20): this was hardcoded to 1.0 ("computed by VolumeProfileAnalyzer
                // above, not yet threaded here") — SignalPredictor learns a real correlation weight
                // for this feature (see its volumeWeight field) and multiplies it in directly, so a
                // constant input contributed zero signal regardless of actual volume conditions.
                // VolumeProfileAnalyzer itself only exposes a boolean verdict, not a reusable ratio,
                // so this computes the same "current bar vs N-bar average" ratio MomentumStrategy
                // and MarketRegimeDetector already use elsewhere, from a fresh small bar fetch.
                double volumeRatio = 1.0;
                try {
                    var volBars = client.getBars(symbol, "15Min", 20);
                    if (volBars.size() >= 10) {
                        double avgVolume = volBars.stream().mapToLong(com.trading.api.model.Bar::volume)
                            .average().orElse(0);
                        long currentVolume = volBars.get(volBars.size() - 1).volume();
                        if (avgVolume > 0) volumeRatio = currentVolume / avgVolume;
                    }
                } catch (Exception ve) {
                    logger.debug("{} {}: volume ratio fetch failed, using neutral 1.0: {}",
                        profilePrefix, symbol, ve.getMessage());
                }
                var setup = new com.trading.ai.SignalPredictor.TradingSetup(
                    currentVix,
                    now.getHour(),
                    now.getDayOfWeek(),
                    volumeRatio,
                    recentWinRate,
                    80 // pattern confidence
                );

                double winProb = signalPredictor.predictWinProbability(setup);

                // Record ML prediction for dashboard
                com.trading.ai.AIMetricsTracker.getInstance().recordMLPrediction(winProb * 100);

                // Use config threshold instead of hardcoded 0.60
                double minWinRate = config.getPositionSizingDefaultWinRate();
                if (winProb < minWinRate) {
                    logger.info("{} {}: ❌ AI FILTER - Low win probability: {}%, skipping",
                        profilePrefix, symbol, String.format("%.1f", winProb * 100));
                    com.trading.ai.AIMetricsTracker.getInstance().incrementTradesFiltered();
                    return new Blocked(EntryBlockCode.PROBABILITY, "low win probability: " + (winProb * 100) + "%");
                }
                logger.debug("{} {}: ✅ ML prediction: {}% win probability",
                    profilePrefix, symbol, String.format("%.1f", winProb * 100));
            } catch (Exception e) {
                logger.warn("{} {}: ML prediction failed, continuing: {}",
                    profilePrefix, symbol, e.getMessage());
            }
        }

        return new Pass();
    }

    /**
     * Central blocked-buy handler: stamps riskGate.blockedBuys() map, persists to DB, and emits
     * a structured [BUY_BLOCKED] log line. All entry gates call this instead of
     * writing to riskGate.blockedBuys() + logger separately, so every rejection is captured.
     */
    private void blockBuy(String symbol, String reason, double price, MarketRegime regime, double vix) {
        riskGate.blockedBuys().put(symbol, reason);
        // Dedupe the log line + DB row: every symbol is re-evaluated every 10-20s cycle, so a
        // standing block (cooldown, max positions, stagger...) would otherwise write thousands of
        // identical rows a day. Digits are normalised so "42 min remaining" / "41 min remaining"
        // count as the same block.
        String key = symbol + "|" + reason.replaceAll("\\d+(\\.\\d+)?", "#");
        long now = System.currentTimeMillis();
        Long last = recentBlockPersist.get(key);
        if (last != null && now - last < BLOCK_PERSIST_DEDUPE_MS) {
            return;
        }
        recentBlockPersist.put(key, now);
        if (recentBlockPersist.size() > 2_000) {
            recentBlockPersist.entrySet().removeIf(e -> now - e.getValue() > BLOCK_PERSIST_DEDUPE_MS);
        }
        logger.info("[BUY_BLOCKED] {} {} price=${} reason={}",
            profile.name(), symbol, String.format("%.2f", price), reason);
        database.saveBlockedEntry(symbol, profile.name(), reason, price,
            regime != null ? regime.name() : "UNKNOWN", vix);
    }

    private static final long BLOCK_PERSIST_DEDUPE_MS = 5 * 60_000L;
    private final com.trading.ops.EventDayDetector eventDayDetector;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> recentBlockPersist =
        new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Blocks new entries while an existing position is bleeding — prevents compounding risk
     * by adding fresh capital when the account is already under stress.
     */
    private Blocked heldPositionBlock(String profilePrefix, String candidateSymbol) {
        for (var entry : riskGate.globalHeldSymbols().entrySet()) {
            if (!entry.getValue().equals(profilePrefix)) continue;
            String heldSymbol = entry.getKey();
            try {
                var pos = portfolio.getPosition(heldSymbol);
                if (pos.isEmpty()) continue;
                var bar = client.getLatestBar(heldSymbol);
                var quality = LiveBarQuality.assess(bar.orElse(null), java.time.Instant.now());
                if (quality != LiveBarQuality.FRESH) {
                    return new Blocked(EntryBlockCode.HELD_DATA, "held position market data " + quality + ": " + heldSymbol);
                }
                double heldCurrentPrice = bar.get().close();
                double entryPrice = pos.get().entryPrice();
                double lossPct = (heldCurrentPrice - entryPrice) / entryPrice * 100.0;
                if (lossPct <= -0.20) {
                    logger.info("{} {} BUY BLOCKED — {} already at {}% loss, holding off new entries",
                        profilePrefix, candidateSymbol, heldSymbol, String.format("%.2f", lossPct));
                    return new Blocked(EntryBlockCode.HELD_LOSS, "existing position is in significant loss");
                }
            } catch (Exception e) {
                logger.warn("{} heldPositionBlock: error checking {}: {}",
                    profilePrefix, heldSymbol, e.getMessage());
                return new Blocked(EntryBlockCode.HELD_DATA, "held position market data unavailable: " + heldSymbol);
            }
        }
        return null;
    }
}
