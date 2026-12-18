package com.trading.ops;

import com.trading.persistence.TradeDatabase;
import java.time.Instant;
import java.util.*;

/** Aggregate local evidence only. A submission attempt never certifies broker acceptance. */
public final class SessionDiagnostics {
    private SessionDiagnostics() {}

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
        var rejects = new TreeMap<String,Integer>();
        for (var row : details) {
            buys += row.buys();
            sells += row.sells();
            attempts += row.attempts();
            if (!"SCANNED".equals(row.outcome())) stops.merge(row.outcome(), 1, Integer::sum);
            for (String code : row.reasons().split(",")) {
                if (!code.isBlank()) rejects.merge(code, 1, Integer::sum);
            }
        }
        boolean partial = details.size() != cycles + failed || buys + sells + holds != evaluated;
        Instant end = now.isBefore(close) ? now : close;
        boolean lag = last == null || last.isBefore(end.minusSeconds(300)) || last.isAfter(now);
        String status = cycles + failed == 0 ? "NO_DATA" : lag ? "DELAYED" : partial ? "PARTIAL" : "OBSERVED";
        String explanation;
        if (cycles + failed == 0) explanation = "No cycle telemetry yet.";
        else if (evaluated == 0) explanation = "No strategy evaluations recorded. Check cycle stops and rejected bars.";
        else if (attempts > 0) explanation = "Buy submission attempted. Check Alpaca for order status and fills.";
        else if (holds == evaluated) explanation = "All recorded evaluations returned HOLD.";
        else if (details.isEmpty()) explanation = "Buy and sell counts unavailable for these cycles.";
        else if (buys == 0) explanation = "No BUY signal in the detailed cycles.";
        else explanation = "BUY signals recorded without a submission attempt in the detailed cycles.";
        if (attempts == 0 && (evaluated == 0 || buys > 0)) {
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
        result.put("rejections", rejects);
        result.put("lastOutcome", details.isEmpty() ? null : details.getLast().outcome());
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
