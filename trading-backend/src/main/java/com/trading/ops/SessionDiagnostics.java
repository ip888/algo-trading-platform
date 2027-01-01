package com.trading.ops;

import com.trading.persistence.TradeDatabase;
import com.trading.strategy.MtfEntryAudit;
import java.time.Instant;
import java.util.*;

/** Aggregate local evidence only. A submission attempt never certifies broker acceptance. */
public final class SessionDiagnostics {
    private SessionDiagnostics() {}

    private static final Set<String> OUTCOMES = Set.of("SCANNED", "CYCLE_ERROR", "URGENT_EXIT",
        "RECONCILIATION", "EMERGENCY", "PAUSED", "HEARTBEAT", "BREAKER_UNKNOWN", "BREAKER_TRIPPED",
        "PORTFOLIO_STOP", "MARKET_CLOSED", "ENTRY_WINDOW", "DRAWDOWN", "EOD_CALENDAR_UNKNOWN",
        "MARKET_CLOCK_UNKNOWN_OR_CLOSED", "EOD_CLOCK_UNKNOWN_OR_CLOSED", "EOD_UNKNOWN",
        "EOD_UNRESOLVED", "EOD_COMPLETE", "EOD_MISSED_CLOSE", "EOD_BROKER_FLAT",
        "EOD_FLAT_RECONCILIATION_UNKNOWN", "EOD_CLOSE_UNKNOWN");
    // Only signals that reached a BUY gate have these markers. Old ENTRY_REGIME_*
    // records mix scan and signal observations, so never infer BUY counts from them.
    private static final Set<String> SOURCES = Set.of("SOURCE_VIX", "SOURCE_VIXY_PROXY",
            "SOURCE_SPY_REALIZED", "SOURCE_UNAVAILABLE");
    private static final Set<String> PHASES = Set.of("PHASE_WAIT_DATA", "PHASE_EXIT_ONLY", "PHASE_READY");
    private static final Set<String> RULES = Arrays.stream(com.trading.strategy.StrategyGate.values())
            .map(Enum::name).collect(java.util.stream.Collectors.toUnmodifiableSet());
    private static final Set<String> SHADOW = auditCodes();
    private static Set<String> auditCodes() {
        var codes = new HashSet<String>();
        for (var r : MtfEntryAudit.Route.values()) {
            for (var o : MtfEntryAudit.Outcome.values()) {
                String code = new MtfEntryAudit.Observation(r, o).code();
                codes.add(code + "_LIVE_BUY");
                codes.add(code + "_LIVE_OTHER");
            }
        }
        return Set.copyOf(codes);
    }
    private static final Set<String> DECISIONS = Set.of("DEC_MTF_SELL", "DEC_STRATEGY_SELL", "DEC_BUY",
            "DEC_MTF_HOLD", "DEC_MTF_UNAVAILABLE", "DEC_MTF_ALIGNMENT", "DEC_MTF_VETO", "DEC_ORB_VETO",
            "DEC_TREND_VETO", "DEC_VOLUME_VETO", "DEC_INTRADAY_VETO", "DEC_RSI_VETO", "DEC_MOMENTUM_WAIT",
            "DEC_INTRADAY_CONFIRMATION", "DEC_HISTORY", "DEC_ERROR", "DEC_STRATEGY_HOLD");
    private static final Set<String> EXPECTANCY = Set.of("EV_UNAVAILABLE","EV_NO_HISTORY","EV_SPARSE",
            "EV_POSITIVE","EV_NONPOSITIVE","EV_NO_NET_TARGET","EV_MATCHED","EV_MATCH_SPARSE","EV_NO_MATCH");
    private static final Set<String> SCAN_INPUTS = Set.of("SCAN_FIVE_REPAIRED","SCAN_BATCH_FAILED",
            "SCAN_SINGLE_READ","SCAN_WHOLE_POSSIBLE","SCAN_PRICE_UNKNOWN","SCAN_ABOVE_CEILING","SCAN_LAGGED_MINUTE");
    private static final Set<String> EVENTS = Set.of("EVENT_NEW_BAR", "EVENT_WAIT_BAR", "EVENT_REPEATED",
            "EVENT_STALE_BAR", "EVENT_INVALID_BAR");
    private static final Set<String> VOL_DETAILS = Set.of("VOL_HISTORY_UNAVAILABLE", "VOL_INPUT_INVALID",
            "VOL_OUTSIDE_WINDOW", "VOL_WINDOW_INCOMPLETE", "VOL_READ_FAILED", "VOL_SCAN_RECOVERED",
            "VOL_PROXY_RECOVERED", "VOL_WINDOW_RECOVERED");
    private static final Set<String> MODES = Set.of("MODE_STRONG_BULL", "MODE_WEAK_BULL",
            "MODE_STRONG_BEAR", "MODE_WEAK_BEAR", "MODE_HIGH_VOLATILITY", "MODE_RANGE_BOUND");
    private static final Set<String> REGIME_INPUTS = Set.of("REGIME_NO_VOLATILITY",
        "REGIME_NO_DAILY_FACTORS", "REGIME_NO_INPUTS", "REGIME_INVALID_INPUT", "REGIME_SCAN_EXIT_ONLY");
    private static final Set<String> BUY_REGIME_STOPS = Set.of("BUY_REGIME_UNKNOWN", "BUY_REALIZED_RESTRICTED",
        "BUY_REGIME_EXIT_ONLY", "BUY_RECHECK_UNKNOWN", "BUY_RECHECK_EXIT_ONLY", "BUY_RECHECK_CHANGED");

    private static final Set<String> SIZE_LIMITS = Set.of("SIZE_BASE", "SIZE_BEAR_STREAK", "SIZE_ADAPTIVE",
        "SIZE_BUYING_POWER", "SIZE_ANOMALY", "SIZE_PREDICTOR", "SIZE_ATR", "SIZE_PARITY", "SIZE_TIER", "SIZE_AFTERNOON");

    private static final Set<String> REASONS = Set.of("ETF24_BEAR_VETO","ETF24_BAND_VETO",
        "ETF24_STALE","ETF24_TARGET_COST","BLACKLIST", "MARKET_CLOCK_UNKNOWN_OR_CLOSED",
        "DB_OPEN", "OFF_TARGET", "ENTRY_CAP", "POSITION_CAP", "EXISTING_POSITION", "SCALP_ONLY",
        "EOD_ENTRY_WINDOW", "PAUSED", "PENDING_BUY", "ENTRY_FILTER", "SIZING", "FRACTIONAL",
        "MIN_NOTIONAL", "POST_EXIT_UNVERIFIED", "FINAL_RISK", "FINAL_AFFORDABILITY", "FINAL_FUNDS_UNAVAILABLE",
        "URGENT_STATE_UNKNOWN", "URGENT_SELL_INTENT_PENDING", "URGENT_AMENDMENT_PENDING",
        "URGENT_ORDERS_UNKNOWN", "URGENT_ORDERS_UNRESOLVED", "URGENT_POSITION_HELD",
        "URGENT_ENTRY_INTENT_UNRESOLVED", "URGENT_JOURNAL_CHANGED", "URGENT_LOCAL_HISTORY_UNRESOLVED");

    private static String publicOutcome(String value) {
        return value != null && OUTCOMES.contains(value) ? value : "UNCLASSIFIED";
    }

    private static final Set<String> ENTRY_BLOCKS = Arrays.stream(EntryBlockCode.values())
            .map(EntryBlockCode::code).collect(java.util.stream.Collectors.toUnmodifiableSet());

    private static String publicReason(String value) {
        if (ENTRY_BLOCKS.contains(value)) return value;
        if (REASONS.contains(value)) return value;
        // Fixed bar-stage/quality names only, never a permissive pattern accepting identifiers.
        for (String stage : List.of("ANALYSIS", "SCALP", "ENTRY", "SIZED", "SUBMISSION", "FINAL")) {
            for (var quality : com.trading.api.model.LiveBarQuality.values()) {
                if (value.equals(stage + "_" + quality.name())) return value;
            }
        }
        return "UNCLASSIFIED";
    }

    public static Map<String,Object> read(TradeDatabase db, String broker, Instant open, Instant close, Instant now) {
        if (now.isBefore(open)) return Map.of("status", "PRE_MARKET", "open", open.toString());
        int cycles = 0, failed = 0, evaluated = 0, holds = 0, missing = 0, stale = 0, errors = 0;
        Instant last = null;
        var snapshot = db.sessionSnapshot(broker, open, close);
        for (var b : snapshot.buckets()) {
            if (!broker.equalsIgnoreCase(b.broker()) || !broker.equalsIgnoreCase(b.profile())) continue;
            cycles += b.completedCycles();
            failed += b.failedCycles();
            evaluated += b.evaluated();
            holds += b.holds();
            missing += b.dataSkips();
            stale += b.staleBars();
            errors += b.symbolErrors();
            if (b.lastCompleted() != null) last = b.lastCompleted();
        }
        var details = snapshot.details();
        int buys = 0, sells = 0, attempts = 0;
        var stops = new TreeMap<String,Integer>();
        var stopAlerts = new TreeMap<String,Integer>();
        var rejects = new TreeMap<String,Integer>();
        var regimeInputs = new TreeMap<String,Integer>();
        var sources = new TreeMap<String,Integer>();
        var buyRegimeStops = new TreeMap<String,Integer>();
        var fractionalLimits = new TreeMap<String,Integer>();
        int recoveredMinutes = 0;
        var phases = new TreeMap<String,Integer>();
        var expectancy = new TreeMap<String,Integer>();
        var etfBands = new TreeMap<String,Integer>();
        var scanInputs = new TreeMap<String,Integer>();
        var events = new TreeMap<String,Integer>();
        var rules = new TreeMap<String,Integer>();
        var probes = new TreeMap<String,Integer>();
        var shadow = new TreeMap<String,Integer>();
        var decisions = new TreeMap<String,Integer>();
        String lastPhase = null;
        var buySources = new TreeMap<String,Integer>();
        var detailsByCause = new TreeMap<String,Integer>();
        var modes = new TreeMap<String,Integer>();
        var transitions = new TreeMap<String,Integer>();
        var byMode = new TreeMap<String,Map<String,Integer>>();
        Instant lastUnknownBuy = null;
        int unknownBuyCycles = 0, openingUnknownBlocks = 0;
        String lastSource = null;
        for (var row : details) {
            buys += row.buys();
            sells += row.sells();
            attempts += row.attempts();
            if (!"SCANNED".equals(row.outcome())) stops.merge(publicOutcome(row.outcome()), 1, Integer::sum);
            lastPhase = null;
            int sourceCount = 0, unknownBlocks = 0;
            String source = null;
            String[] codes = (row.reasons() == null ? "" : row.reasons()).split(",");
            String mode = null, raw = null;
            int modeCount = 0, rawCount = 0;
            for (String code : codes) {
                if (MODES.contains(code)) {
                    mode = code.substring(5);
                    modeCount++;
                } else if (code.startsWith("RAW_") && MODES.contains("MODE_" + code.substring(4))) {
                    raw = code.substring(4);
                    rawCount++;
                }
            }
            // Old rows lack raw observations. Never infer a transition on an ambiguous row.
            if (modeCount == 1 && rawCount == 1)
                transitions.merge(raw + "_TO_" + mode, 1, Integer::sum);
            for (String code : codes) {
                if (code.startsWith("RAW_")) continue;
                if (modeCount == 1 && (DECISIONS.contains(code)
                        || (code.startsWith("RULE_") || code.startsWith("PROBE_"))
                            && RULES.contains(code.substring(code.indexOf('_')+1)))) {
                    byMode.computeIfAbsent(mode, unused -> new TreeMap<>()).merge(code,1,Integer::sum);
                }
                if (SOURCES.contains(code)) {
                    source = code.substring("SOURCE_".length());
                    sourceCount++;
                    sources.merge(source, 1, Integer::sum);
                } else if (PHASES.contains(code)) {
                    lastPhase = code.substring("PHASE_".length());
                    phases.merge(lastPhase, 1, Integer::sum);
                } else if (code.startsWith("RULE_") || code.startsWith("PROBE_")) {
                    var name = code.substring(code.indexOf('_') + 1);
                    if (RULES.contains(name))
                        (code.startsWith("RULE_") ? rules : probes).merge(name, 1, Integer::sum);
                } else if (code.startsWith("SHADOW_")) {
                    // Never treat a diagnostic from a different version as a live rejection.
                    if (SHADOW.contains(code)) shadow.merge(code.substring("SHADOW_".length()), 1, Integer::sum);
                } else if (DECISIONS.contains(code)) {
                    decisions.merge(code.substring("DEC_".length()), 1, Integer::sum);
                } else if (EVENTS.contains(code)) {
                    events.merge(code.substring("EVENT_".length()), 1, Integer::sum);
                } else if (VOL_DETAILS.contains(code)) {
                    detailsByCause.merge(code, 1, Integer::sum);
                } else if (MODES.contains(code)) {
                    modes.merge(code.substring("MODE_".length()), 1, Integer::sum);
                } else if (SIZE_LIMITS.contains(code)) {
                    fractionalLimits.merge(code, 1, Integer::sum);
                } else if ("ETF24_QUIET".equals(code) || "ETF24_NORMAL".equals(code) || "ETF24_FAST".equals(code)) {
                    etfBands.merge(code.substring(6),1,Integer::sum);
                } else if (EXPECTANCY.contains(code)) {
                    expectancy.merge(code.substring(3),1,Integer::sum);
                } else if (SCAN_INPUTS.contains(code)) {
                    scanInputs.merge(code.substring(5),1,Integer::sum);
                } else if ("SCAN_MINUTE_RECOVERED".equals(code)) {
                    recoveredMinutes++;
                } else if (REGIME_INPUTS.contains(code)) {
                    regimeInputs.merge(code, 1, Integer::sum);
                } else if (BUY_REGIME_STOPS.contains(code)) {
                    buyRegimeStops.merge(code, 1, Integer::sum);
                    if ("BUY_REGIME_UNKNOWN".equals(code)) unknownBlocks++;
                } else if ("STOP_AUDIT_UNKNOWN".equals(code) || "STOP_AUDIT_UNVERIFIED".equals(code)
                        || "STOP_AUDIT_HELD_LINKED".equals(code) || "RISK_SCAN_INCOMPLETE".equals(code)) {
                    stopAlerts.merge(code, 1, Integer::sum);
                } else if (!code.isBlank()) rejects.merge(publicReason(code), 1, Integer::sum);
            }
            // Join only markers from the same cycle. No inference about accepted orders.
            lastSource = sourceCount == 1 ? source : null;
            if (row.buys() > 0) buySources.merge(lastSource == null ? "UNCLASSIFIED" : lastSource,
                    row.buys(), Integer::sum);
            if (unknownBlocks > 0) {
                unknownBuyCycles++;
                lastUnknownBuy = row.end();
                if (row.end().isBefore(open.plusSeconds(11 * 60))) openingUnknownBlocks += unknownBlocks;
            }
        }
        boolean partial = details.size() != cycles + failed || buys + sells + holds != evaluated;
        Instant end = now.isBefore(close) ? now : close;
        boolean lag = last == null || last.isBefore(end.minusSeconds(300)) || last.isAfter(now)
                || (!details.isEmpty() && details.getLast().end().isAfter(now));
        String status = cycles + failed == 0 ? "NO_DATA" : lag ? "DELAYED" : partial ? "PARTIAL" : "OBSERVED";
        String explanation;
        String entryObservation;
        if (cycles + failed == 0) { explanation = "No cycle telemetry yet."; entryObservation = "NO_DATA"; }
        else if (details.isEmpty()) { explanation = "Buy and sell counts unavailable for these cycles."; entryObservation = "UNKNOWN"; }
        else if (lag) { explanation = "Cycle telemetry is delayed. Recorded evidence may no longer represent current activity."; entryObservation = "DELAYED"; }
        else if (partial) { explanation = "Partial cycle coverage; signal and submission counts describe only recorded evidence."; entryObservation = "PARTIAL"; }
        else if (evaluated == 0) { explanation = "No strategy evaluations recorded. Check cycle stops and rejected bars."; entryObservation = "NO_EVALUATIONS"; }
        else if (attempts > 0) { explanation = "Buy submission attempted. Check Alpaca for order status and fills."; entryObservation = "BUY_ATTEMPT_RECORDED"; }
        else if (holds == evaluated) { explanation = "All recorded evaluations returned HOLD."; entryObservation = "ALL_HOLD"; }
        else if (buys == 0) { explanation = "No BUY signal in the detailed cycles."; entryObservation = "NO_BUY_SIGNAL_RECORDED"; }
        else { explanation = "BUY signals recorded without a submission attempt in the detailed cycles."; entryObservation = "BUY_WITHOUT_ATTEMPT_RECORDED"; }
        if ("BUY_WITHOUT_ATTEMPT_RECORDED".equals(entryObservation)) {
            if (!buyRegimeStops.isEmpty()) {
                explanation += " Recorded BUY blocks at regime checks: "
                    + buyRegimeStops.values().stream().mapToInt(Integer::intValue).sum() + ".";
            } else {
                explanation += " Scan skips alone cannot identify the cause for a BUY.";
            }
        } else if ("NO_EVALUATIONS".equals(entryObservation)) {
            var counts = evaluated == 0 && !stops.isEmpty() ? stops : rejects;
            if (!counts.isEmpty()) {
                var top = Collections.max(counts.entrySet(), Map.Entry.comparingByValue());
                explanation += " Most common recorded skip: " + top.getKey() + " (" + top.getValue() + ").";
            }
        }
        var result = new LinkedHashMap<String,Object>();
        result.put("status", status);
        result.put("open", open.toString());
        result.put("close", close.toString());
        result.put("lastCompleted", last == null ? null : last.toString());
        result.put("completed", cycles);
        result.put("failed", failed);
        result.put("evaluated", evaluated);
        result.put("hold", holds);
        result.put("missing", missing);
        result.put("staleOrInvalid", stale);
        result.put("errors", errors);
        result.put("partial", partial);
        result.put("detailedCycles", details.size());
        result.put("detailStart", details.isEmpty() ? null : details.getFirst().end().toString());
        result.put("buy", details.isEmpty() ? null : buys);
        result.put("sell", details.isEmpty() ? null : sells);
        result.put("buyAttempts", details.isEmpty() ? null : attempts);
        result.put("cycleStops", stops);
        result.put("stopCoverageWarnings", stopAlerts);
        result.put("rejections", rejects);
        result.put("volatilitySources", sources);
        result.put("entryPhases", phases);
        result.put("entryBarEvents", events);
        result.put("entryExpectancy",expectancy);
        result.put("etf24Candidates",etfBands);
        result.put("scanInputs", scanInputs);
        result.put("decisionReasons", decisions);
        result.put("strategyGates", rules);
        result.put("shadowStrategyGates", probes);
        result.put("mtfShadow", shadow);
        result.put("lastEntryPhase", lastPhase);
        result.put("buySignalsBySource", buySources);
        result.put("lastScanSource", lastSource);
        result.put("volatilityDetails", detailsByCause);
        result.put("recordedRegimes", modes);
        result.put("regimeRouting", transitions);
        result.put("decisionsByRegime", byMode);
        result.put("unknownBuyCycles", unknownBuyCycles);
        result.put("unknownBuyBlocksFirst11Minutes", openingUnknownBlocks);
        result.put("lastUnknownBuyCycle", lastUnknownBuy == null ? null : lastUnknownBuy.toString());
        result.put("regimeScanWarnings", regimeInputs);
        result.put("buyRegimeStops", buyRegimeStops);
        result.put("fractionalLimits", fractionalLimits);
        result.put("recoveredMinutes", recoveredMinutes);
        result.put("lastOutcome", details.isEmpty() ? null : publicOutcome(details.getLast().outcome()));
        result.put("entryObservation", entryObservation);
        // This GET endpoint is anonymous. Even ratios or coarse utilization bands are
        // private account evidence, not suitable for persistence by public diagnostics.
        result.put("capitalUtilizationAvailable", false);
        result.put("explanation", explanation);
        if (!now.isBefore(close)) result.put("postClose", postClose(db, broker, close, now));
        return result;
    }

    /** Separate, allowlisted local EOD telemetry, never part of regular-session totals. */
    private static Map<String,Object> postClose(TradeDatabase db, String broker, Instant close, Instant now) {
        var fields = new LinkedHashMap<String,Object>();
        fields.put("status", "NO_DATA");
        fields.put("outcome", null);
        fields.put("observedAt", null);
        var zone = java.time.ZoneId.of("America/New_York");
        var nextDate = close.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant();
        // Include a row recorded in the current millisecond, never a future row or the next session.
        var until = now.plusMillis(1).isBefore(nextDate) ? now.plusMillis(1) : nextDate;
        if (!until.isAfter(close)) return fields;
        var latest = db.latestScanDetail(broker, close, until);
        if (latest.isEmpty()) return fields;
        var row = latest.get();
        fields.put("observedAt", row.end().toString());
        var allowed = Set.of("EOD_MISSED_CLOSE", "EOD_BROKER_FLAT", "EOD_FLAT_RECONCILIATION_UNKNOWN",
                "EOD_CLOSE_UNKNOWN", "EOD_CALENDAR_UNKNOWN", "EOD_CLOCK_UNKNOWN_OR_CLOSED");
        boolean recognized = allowed.contains(row.outcome());
        fields.put("outcome", recognized ? row.outcome() : null);
        if (row.end().isAfter(now) || row.end().isBefore(now.minusSeconds(300))) {
            fields.put("status", "DELAYED");
        } else if (!recognized || row.outcome().contains("UNKNOWN")) {
            fields.put("status", "UNKNOWN");
        } else {
            fields.put("status", "OBSERVED");
        }
        return fields;
    }
}
