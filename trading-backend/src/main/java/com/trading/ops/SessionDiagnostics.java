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
        return result;
    }
}
