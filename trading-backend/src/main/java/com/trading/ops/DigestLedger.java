package com.trading.ops;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.config.Config;
import com.trading.persistence.TradeDatabase;
import com.trading.persistence.TradeDatabase.TradeRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Read-only projections over immutable close-time evidence. A changed SQLite row is
 * evidence of a ledger revision, never evidence that a broker fill was verified.
 */
final class DigestLedger {
    private static final Logger logger = LoggerFactory.getLogger(DigestLedger.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final String GAP_PREFIX = "DB P&L differs from Alpaca equity change by ";

    private final TradeDatabase database;
    private final String broker;
    private final Config config;

    DigestLedger(TradeDatabase database, String broker, Config config) {
        this.database = database;
        this.broker = broker;
        this.config = config;
    }

    String read(String key) {
        String json = database.loadBotState("digest:" + key);
        if (json == null) return null;
        return encode(project(Map.of(key, json)).getFirst());
    }

    List<String> history(int days) {
        var newest = new TreeMap<>(database.loadBotStateWithPrefix("digest:2")).descendingMap();
        var selected = new LinkedHashMap<String, String>();
        for (var entry : newest.entrySet()) {
            selected.put(entry.getKey().substring("digest:".length()), entry.getValue());
            if (selected.size() >= Math.max(1, days)) break;
        }
        return project(selected).stream().map(DigestLedger::encode).toList();
    }

    // One SQLite statement for the whole requested range, including early hours UTC
    // belonging to the previous ET day. Do not fill in days without a stored digest.
    List<Map<String, Object>> project(Map<String, String> snapshots) {
        var result = new ArrayList<Map<String, Object>>();
        var valid = new TreeMap<LocalDate, Map<String, Object>>();
        snapshots.forEach((key, json) -> {
            try {
                Map<String, Object> digest = JSON.readValue(json, new TypeReference<>() {});
                LocalDate date = LocalDate.parse((String) digest.get("date"));
                if (!"latest".equals(key) && !date.toString().equals(key)) {
                    throw new IllegalArgumentException("Digest date does not match its key");
                }
                valid.put(date, digest);
                result.add(digest);
            } catch (Exception invalid) {
                logger.warn("Invalid daily digest snapshot for {}", key);
                result.add(Map.of("date", key, "tradeSummaryStatus", "INVALID_SNAPSHOT",
                    "alerts", List.of("Stored daily digest is invalid.")));
            }
        });
        if (valid.isEmpty()) return result;
        Map<LocalDate, List<TradeRow>> byDate;
        try {
            var rows = database.getClosedTradesBetween(broker, valid.firstKey().atStartOfDay(ET).toInstant(),
                valid.lastKey().plusDays(1).atStartOfDay(ET).toInstant());
            byDate = rows.stream().collect(Collectors.groupingBy(t -> t.exitTime().atZone(ET).toLocalDate()));
        } catch (RuntimeException unavailable) {
            logger.warn("Daily digest refresh failed for {} through {}", valid.firstKey(), valid.lastKey(), unavailable);
            for (var digest : valid.values()) {
                digest.put("tradeSummaryStatus", "LEDGER_UNAVAILABLE");
                var alerts = messages(digest.get("alerts"));
                alerts.add("Closed trades unavailable. Showing the stored digest.");
                digest.put("alerts", alerts);
            }
            return result;
        }
        valid.forEach((date, digest) -> refresh(digest, byDate.getOrDefault(date, List.of())));
        return result;
    }

    private void refresh(Map<String, Object> digest, List<TradeRow> trades) {
        var current = new LinkedHashMap<String, Object>();
        DailyCloseJob.writeTradeSummary(current, trades);
        // Keep additive analytics outside the historical reconciliation comparison.
        digest.put("byStrategyRegime", com.trading.strategy.ExpectedValueEngine
                .before(trades,java.time.Instant.MAX).report());
        var original = new LinkedHashMap<String, Object>();
        current.keySet().forEach(key -> original.put(key, digest.get(key)));
        if (current.equals(original)) {
            digest.put("tradeSummaryStatus", "UNCHANGED");
            return;
        }
        for (String key : List.of("gap", "alerts", "notes")) {
            if (digest.containsKey(key)) original.put(key, digest.get(key));
        }
        digest.put("originalTradeSummary", original);
        digest.put("tradeSummaryStatus", "UPDATED_FROM_DB");
        digest.putAll(current);

        // Keep close-time outages, open positions, fill audit, coverage and equity intact.
        var alerts = messages(digest.get("alerts"));
        alerts.removeIf(a -> a.startsWith(GAP_PREFIX));
        digest.remove("gap");
        if (digest.get("brokerEquityDelta") instanceof Number delta && Double.isFinite(delta.doubleValue())) {
            double gap = DailyCloseJob.round2((double) current.get("dbNetPnL") - delta.doubleValue());
            digest.put("gap", gap);
            double limit = digest.get("gapAlertLimitUsd") instanceof Number n
                ? n.doubleValue() : config.getDigestGapAlertUsd();
            if (Boolean.TRUE.equals(digest.get("comparable"))
                    && digest.get("openPositions") instanceof Number n && n.intValue() == 0
                    && Math.abs(gap) > limit) alerts.add(gapAlert(gap, limit));
        } else {
            digest.put("comparable", false);
        }
        digest.put("alerts", alerts);
        if (!current.get("trades").equals(original.get("trades"))) {
            var notes = messages(digest.get("notes"));
            Object explanation = digest.get("sessionDiagnostics") instanceof Map<?, ?> scans
                ? scans.get("explanation") : null;
            notes.removeIf(note -> note.startsWith("Quiet day (") || note.equals(explanation));
            digest.put("notes", notes);
        }
    }

    static String gapAlert(double gap, double limit) {
        return GAP_PREFIX + String.format("$%.2f (limit $%.2f)", gap, limit);
    }

    private static List<String> messages(Object value) {
        var result = new ArrayList<String>();
        if (value instanceof List<?> list) list.forEach(item -> result.add(String.valueOf(item)));
        return result;
    }

    private static String encode(Map<String, Object> digest) {
        try {
            return JSON.writeValueAsString(digest);
        } catch (Exception invalid) {
            throw new IllegalStateException("Cannot serialize daily digest", invalid);
        }
    }
}
