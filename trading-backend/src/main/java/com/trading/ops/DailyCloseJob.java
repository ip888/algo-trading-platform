package com.trading.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.api.BrokerClient;
import com.trading.api.ResilientBrokerClient;
import com.trading.config.Config;
import com.trading.persistence.TradeDatabase;
import com.trading.persistence.TradeDatabase.TradeRow;
import com.trading.websocket.TradingWebSocketHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Optional;

/**
 * End-of-day job: re-price the day's trades from real Alpaca fills, then build, persist and (if needed)
 * alert on a daily digest.
 *
 * Why it exists: Fly's log buffer only holds ~40 minutes, so by the time anyone looks, the trading day's
 * evidence is gone. The digest is stored in {@code bot_state} ("digest:YYYY-MM-DD") and served by
 * /api/digest/*, so every day's outcome, attribution and broker-vs-DB gap survives restarts.
 *
 * Alerting: a comparable (flat) day whose |DB P&L − Alpaca equity change| exceeds DIGEST_GAP_ALERT_USD, or
 * any position still open after the close, raises an ERROR log line ([DIGEST_ALERT]) and a dashboard
 * broadcast. It never trades and never throws into the trading loop.
 */
public final class DailyCloseJob {

    private static final Logger logger = LoggerFactory.getLogger(DailyCloseJob.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final LocalTime RUN_AFTER = LocalTime.of(16, 10);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static volatile DailyCloseJob instance;

    private final TradeDatabase database;
    private final BrokerClient client;
    private final Config config;
    private final String brokerName;
    private final DigestLedger ledger;

    public DailyCloseJob(TradeDatabase database, BrokerClient client, Config config, String brokerName) {
        this.database = database;
        this.client = client;
        this.config = config;
        this.brokerName = brokerName;
        this.ledger = new DigestLedger(database, brokerName, config);
    }

    public static void register(DailyCloseJob job) { instance = job; }
    public static DailyCloseJob instance() { return instance; }

    private record Session(Instant open, Instant close) {}
    private LocalDate cachedDate;
    private Optional<Session> cachedSession;
    private Instant retryCalendarAfter = Instant.MIN;

    // null means unavailable; Optional.empty() is a confirmed exchange holiday.
    private synchronized Optional<Session> calendar(LocalDate date, Instant now) {
        if (date.equals(cachedDate) && (cachedSession != null || now.isBefore(retryCalendarAfter))) {
            return cachedSession;
        }
        cachedDate = date;
        cachedSession = null;
        retryCalendarAfter = now.plus(Duration.ofMinutes(5));
        try {
            var rows = client.getMarketCalendar(date);
            if (rows == null || !rows.isArray()) return null;
            if (rows.isEmpty()) return cachedSession = Optional.empty();
            if (rows.size() != 1 || !date.toString().equals(rows.get(0).path("date").asText())) return null;
            var row = rows.get(0);
            var open = date.atTime(LocalTime.parse(row.path("open").asText())).atZone(ET).toInstant();
            var close = date.atTime(LocalTime.parse(row.path("close").asText())).atZone(ET).toInstant();
            if (!close.isAfter(open)) return null;
            return cachedSession = Optional.of(new Session(open, close));
        } catch (Exception e) {
            logger.warn("Trading calendar unavailable for {} ({})", date, e.getClass().getSimpleName());
            return null;
        }
    }

    // Only the background calendar job talks to the broker. Dashboard requests use its cache.
    public Map<String,Object> intraday(Instant now) {
        var day = now.atZone(ET).getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) return Map.of("status", "MARKET_CLOSED");
        Optional<Session> session;
        synchronized (this) {
            if (!now.atZone(ET).toLocalDate().equals(cachedDate) || cachedSession == null)
                return Map.of("status", "CALENDAR_UNKNOWN");
            session = cachedSession;
        }
        if (session.isEmpty()) return Map.of("status", "MARKET_CLOSED");
        return SessionDiagnostics.read(database, brokerName, session.get().open(), session.get().close(), now);
    }

    /** Poll once a minute; run at most once per trading date, after the close. */
    public void start() {
        Thread.ofVirtual().name("daily-close-job").start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    tick(ZonedDateTime.now(ET));
                    Thread.sleep(Duration.ofSeconds(60));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    logger.warn("DailyCloseJob tick failed: {}", e.getMessage());
                }
            }
        });
        logger.info("DailyCloseJob started (runs ten minutes after the scheduled session close)");
    }

    /** Visible for testing. */
    void tick(ZonedDateTime nowEt) {
        DayOfWeek d = nowEt.getDayOfWeek();
        if (d == DayOfWeek.SATURDAY || d == DayOfWeek.SUNDAY) return;
        LocalDate date = nowEt.toLocalDate();
        // A restart after the digest still needs session hours for read-only diagnostics.
        var session = calendar(date, nowEt.toInstant());
        if (database.loadBotState("digest_done:" + date) != null) return;
        if (session != null && (session.isEmpty()
                || nowEt.toInstant().isBefore(session.get().close().plus(Duration.ofMinutes(10))))) return;
        if (session == null && nowEt.toLocalTime().isBefore(RUN_AFTER)) return;
        runFor(date);
    }

    /** Reconcile fills, build + persist the digest for {@code date} (ET). Safe to re-run (idempotent). */
    public synchronized Map<String, Object> runFor(LocalDate date) {
        var admitted = ResilientBrokerClient.tryBeginBackgroundMutationScope();
        if (admitted.isEmpty()) {
            // No fill corrections, digest, or done timestamp was written. A
            // scheduled tick will sleep normally and may retry next time.
            logger.info("Daily digest deferred: mutation admission closed");
            return Map.of("date", date.toString(), "status", ResilientBrokerClient.BACKGROUND_MUTATION_DEFERRED,
                    "success", false, "error", "Background job deferred; mutation admission closed");
        }
        try (var scope = admitted.orElseThrow()) {
            return runAdmitted(date);
        }
    }

    private Map<String, Object> runAdmitted(LocalDate date) {
        var digest = new LinkedHashMap<String, Object>();
        var alerts = new ArrayList<String>();
        digest.put("date", date.toString());
        try {
            Instant from = date.atStartOfDay(ET).toInstant();
            Instant to = date.plusDays(1).atStartOfDay(ET).toInstant();

            boolean historical = date.isBefore(LocalDate.now(ET));
            String snapshot = historical ? database.loadBotState("digest:" + date) : null;

            // 1) Re-price from real fills (best effort — never blocks the digest)
            var applied = new ArrayList<Map<String, Object>>();
            var skipped = new ArrayList<String>();
            try {
                var trades = database.getClosedTradesBetween(brokerName, from, to);
                var orders = client.getOrderHistory(null, 500);
                var result = FillReconciler.reconcile(trades, orders, 0.03);
                for (var c : result.corrections()) {
                    database.updateTradeFills(c.tradeId(), c.newEntry(), c.newExit(), c.newPnl());
                    var row = new LinkedHashMap<String, Object>();
                    row.put("symbol", c.symbol());
                    row.put("tradeId", c.tradeId());
                    row.put("pnlBefore", round2(c.oldPnl()));
                    row.put("pnlAfter", round2(c.newPnl()));
                    applied.add(row);
                    logger.info("[FILL_RECON] {} #{} pnl {} -> {} (entry {} -> {}, exit {} -> {})", c.symbol(), c.tradeId(),
                        String.format("%.2f", c.oldPnl()), String.format("%.2f", c.newPnl()),
                        String.format("%.3f", c.oldEntry()), String.format("%.3f", c.newEntry()),
                        String.format("%.3f", c.oldExit()), String.format("%.3f", c.newExit()));
                }
                skipped.addAll(result.skipped());
            } catch (Exception e) {
                logger.warn("Fill reconciliation failed: {}", e.getMessage());
                skipped.add("fill reconciliation failed: " + e.getMessage());
            }
            // Explicit historical retries may correct SQLite fills, but must never replace
            // close-time evidence with today's account, blocked entries or incident state.
            if (snapshot != null) {
                var report = new LinkedHashMap<>(ledger.project(Map.of(date.toString(), snapshot)).getFirst());
                report.put("retryFillCorrections", applied);
                report.put("retryFillCorrectionsSkipped", skipped);
                return report;
            }
            digest.put("fillCorrections", applied);
            digest.put("fillCorrectionsSkipped", skipped);

            // 2) Day summary from the (now corrected) DB rows
            List<TradeRow> trades = database.getClosedTradesBetween(brokerName, from, to);
            double net = writeTradeSummary(digest, trades);
            digest.put("byStrategyRegime", com.trading.strategy.ExpectedValueEngine.before(trades,to).report());

            // 3) Broker truth + gap. The account endpoint only knows "today vs last close", so a manual
            // re-run for a PAST date (e.g. a fill-repricing backfill) has no broker figure to compare with.
            digest.put("historical", historical);
            int openPositions = 0;
            double gap = Double.NaN;
            if (!historical) {
                var account = client.getAccount();
                double equity = account == null ? Double.NaN : account.path("equity").asDouble(Double.NaN);
                double lastEquity = account == null ? Double.NaN : account.path("last_equity").asDouble(Double.NaN);
                openPositions = client.getPositions().size();
                digest.put("openPositions", openPositions);
                if (Double.isFinite(equity)) digest.put("equity", round2(equity));
                if (Double.isFinite(lastEquity)) digest.put("lastEquity", round2(lastEquity));
                if (Double.isFinite(equity) && Double.isFinite(lastEquity)) {
                    double brokerDelta = equity - lastEquity;
                    gap = net - brokerDelta;
                    digest.put("brokerEquityDelta", round2(brokerDelta));
                    digest.put("gap", round2(gap));
                    digest.put("comparable", openPositions == 0);
                } else {
                    digest.put("comparable", false);
                    alerts.add("Incomplete broker equity snapshot. Daily equity comparison unavailable.");
                }
            }

            // 4) What the bot declined to do (ET-day window)
            var blocked = new TreeMap<String, Integer>();
            for (var row : database.getBlockedEntries(2, 5000)) {
                try {
                    Instant ts = Instant.parse(String.valueOf(row.get("ts")).replace(' ', 'T') + "Z");
                    if (ts.isBefore(from) || !ts.isBefore(to)) continue;
                } catch (Exception e) { continue; }
                blocked.merge(String.valueOf(row.get("reason")).replaceAll("\\d+(\\.\\d+)?", "#"), 1, Integer::sum);
            }
            digest.put("blockedEntries", blocked);

            // 5) Explain a quiet day at a glance — added 2026-09-30, after a "why isn't the bot
            // trading?" question that took a manual dig through /api/blocked-entries to answer. A
            // gate correctly blocking every candidate (e.g. MARKET_BREADTH_FILTER) is NOT itself a
            // problem, so this is a "notes" entry, not an "alert" — it explains, it doesn't warn.
            var notes = new ArrayList<String>();
            if (trades.size() < 3 && !blocked.isEmpty()) {
                var top = blocked.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
                notes.add(String.format("Quiet day (%d trade%s) — most-blocked reason: \"%s\" (%dx)",
                    trades.size(), trades.size() == 1 ? "" : "s", top.getKey(), top.getValue()));
            }
            digest.put("notes", notes);

            // 6) Alerts
            double limit = config.getDigestGapAlertUsd();
            digest.put("gapAlertLimitUsd", limit);
            if (Double.isFinite(gap) && openPositions == 0 && Math.abs(gap) > limit) {
                alerts.add(DigestLedger.gapAlert(gap, limit));
            }
            if (openPositions > 0) {
                alerts.add(openPositions + " position(s) still open after the close (EOD flatten should have closed them)");
            }
            // 2026-11-05: a stuck emergency stop / heartbeat soft-pause previously went completely
            // unnoticed for days (nothing alerted, dashboard-only visibility). Surface both here so
            // even a day nobody has the dashboard open still gets flagged in the persisted digest.
            if (com.trading.bot.TradingBot.isEmergencyTriggered()) {
                alerts.add("EMERGENCY STOP is currently ACTIVE (reason: "
                    + com.trading.bot.TradingBot.getLastEmergencyTriggerReason()
                    + ") — positions were flattened and new entries are halted until a manual /api/emergency/reset");
            }
            if (com.trading.bot.TradingBot.isHeartbeatPaused()) {
                alerts.add("New entries are currently soft-paused by a heartbeat failure — "
                    + "existing positions/exits are unaffected; this should auto-clear once health recovers");
            }
            var session = calendar(date, Instant.now());
            var coverage = coverage(date, session);
            digest.put("evaluationCoverage", coverage);
            if (session != null && session.isPresent()) {
                try {
                    var scans = SessionDiagnostics.read(database, brokerName, session.get().open(),
                        session.get().close(), Instant.now());
                    digest.put("sessionDiagnostics", scans);
                    if (trades.isEmpty() && notes.isEmpty() && scans.get("explanation") instanceof String message) notes.add(message);
                } catch (RuntimeException unavailable) {
                    digest.put("sessionDiagnostics", Map.of("status", "UNAVAILABLE"));
                }
            }
            String status = (String) coverage.get("status");
            if (!List.of("covered", "market_closed", "scheduled_blackout", "no_eligible_window").contains(status)) {
                alerts.add("Evaluation coverage: " + status + ". " + coverage.get("detail"));
            }
            digest.put("alerts", alerts);

            String json = MAPPER.writeValueAsString(digest);
            database.saveBotState("digest:" + date, json);
            // "done" tracking is about the trading DATE, not whether it's historical — a manual
            // backfill for a past date must mark it done too, or every tick() (which only ever
            // passes "now") would be a no-op anyway; this only matters for repeated manual
            // /api/digest/run calls, which should also be idempotent.
            database.saveBotState("digest_done:" + date, Instant.now().toString());
            if (!historical) {
                database.saveBotState("digest:latest", json);
            }
            logger.info("[DAILY_DIGEST] {} trades={} wins={} dbNet={} gap={} open={} alerts={} historical={}",
                date, trades.size(), digest.get("wins"), String.format("%.2f", net),
                String.format("%.2f", gap), openPositions, alerts.size(), historical);
            for (String a : alerts) {
                logger.error("[DIGEST_ALERT] {} — {}", date, a);
                TradingWebSocketHandler.broadcastActivity("🚨 DAILY DIGEST ALERT " + date + ": " + a, "ERROR");
                // 2026-11-05: these previously only reached the websocket/log — same blind spot
                // as the emergency protocol this whole alerting pass started from.
                com.trading.bot.TradingBot.sendCriticalAlert(
                    "Trading bot: daily digest alert (" + date + ")", a);
            }
        } catch (Exception e) {
            logger.error("Daily digest for {} failed: {}", date, e.getMessage(), e);
            digest.put("error", e.getMessage());
        }
        return digest;
    }

    private Map<String, Object> coverage(LocalDate date, Optional<Session> session) {
        if (session == null) return Map.of("status", "calendar_unknown", "detail", "Broker session hours unavailable.");
        if (session.isEmpty()) return Map.of("status", "market_closed");
        if (config.isEconomicCalendarBlackoutEnabled() && config.getEconomicBlackoutDates().contains(date)) {
            return Map.of("status", "scheduled_blackout");
        }
        int delay = config.isNoTradeOpenWindowEnabled() ? config.getNoTradeOpenWindowMinutes() : 0;
        if (delay < 0) return Map.of("status", "window_unknown", "detail", "Invalid opening window.");
        Instant start = session.get().open().plus(Duration.ofMinutes(delay));
        Instant end = session.get().close();
        // Exclude partial five-minute buckets; evidence outside the eligible interval cannot certify it.
        long first = Math.floorDiv(start.getEpochSecond() + 299, 300) * 300;
        long limit = Math.floorDiv(end.getEpochSecond(), 300) * 300;
        if (first >= limit) return Map.of("status", "no_eligible_window");
        var report = new LinkedHashMap<String, Object>();
        report.put("windowStart", start.toString());
        report.put("windowEnd", end.toString());
        report.put("bucketSeconds", 300);
        report.put("expectedBuckets", (limit - first) / 300);
        try {
            var buckets = new TreeMap<Long, TradeDatabase.EvaluationBucket>();
            for (var row : database.loadEvaluationBuckets(Instant.ofEpochSecond(first), Instant.ofEpochSecond(limit))) {
                if (brokerName.equalsIgnoreCase(row.broker()) && brokerName.equalsIgnoreCase(row.profile())) {
                    buckets.put(row.bucketStart().getEpochSecond(), row);
                }
            }
            int covered = 0, cycles = 0, failed = 0, evaluated = 0, holds = 0, skips = 0, stale = 0, errors = 0;
            int gap = 0, longest = 0;
            Instant last = null;
            for (long t = first; t < limit; t += 300) {
                var row = buckets.get(t);
                if (row != null) {
                    cycles += row.completedCycles();
                    failed += row.failedCycles();
                    evaluated += row.evaluated();
                    holds += row.holds();
                    skips += row.dataSkips();
                    stale += row.staleBars();
                    errors += row.symbolErrors();
                }
                if (row == null || row.completedCycles() == 0 || row.lastCompleted() == null) {
                    gap++;
                    longest = Math.max(gap, longest);
                } else {
                    covered++;
                    last = row.lastCompleted();
                    gap = 0;
                }
            }
            report.put("coveredBuckets", covered);
            report.put("completedCycles", cycles);
            report.put("failedCycles", failed);
            report.put("symbolEvaluations", evaluated);
            report.put("holds", holds);
            report.put("missingBars", skips);
            report.put("staleBars", stale);
            report.put("symbolErrors", errors);
            report.put("lastCompleted", last == null ? null : last.toString());
            report.put("longestUncoveredMinutes", longest * 5);
            String status;
            if (buckets.isEmpty()) status = "telemetry_unavailable";
            else if (longest > 0) status = "missing_cycle_evidence";
            else if (failed + skips + stale + errors > 0) status = "degraded";
            else if (evaluated == 0) status = "no_symbol_evaluations";
            else status = "covered";
            report.put("status", status);
            report.put("detail", String.format("Last completed cycle: %s. Longest interval of empty completion buckets: %d min. "
                + "Completed cycles: %d; failed: %d; symbol evaluations: %d; HOLD: %d; missing/stale bars: %d/%d; symbol errors: %d.",
                last == null ? "unknown" : last, longest * 5, cycles, failed, evaluated, holds, skips, stale, errors));
        } catch (RuntimeException e) {
            report.put("status", "telemetry_unavailable");
            report.put("detail", "Could not read session evaluation evidence.");
        }
        return report;
    }

    /** Stored close-time evidence with current SQLite trade totals. Never invokes the broker. */
    public String loadDigest(String dateOrLatest) {
        return ledger.read(dateOrLatest);
    }

    /** Refreshed daily digests, newest first. */
    public List<String> loadHistory(int days) {
        return ledger.history(days);
    }

    static double writeTradeSummary(Map<String, Object> digest, List<TradeRow> trades) {
        int wins = 0;
        double net = 0;
        var bySource = new TreeMap<String, double[]>();   // n, wins, net
        var byExit = new TreeMap<String, double[]>();
        var bySymbol = new TreeMap<String, double[]>();
        int scalpTrades = 0;
        for (TradeRow t : trades) {
            net += t.pnl();
            if (t.pnl() > 0) wins++;
            String src = sourceOf(t);
            if ("SCALP".equals(src)) scalpTrades++;
            add(bySource, src, t.pnl());
            add(byExit, t.exitReason() == null ? "unknown" : t.exitReason(), t.pnl());
            add(bySymbol, t.symbol(), t.pnl());
        }
        digest.put("trades", trades.size());
        digest.put("wins", wins);
        digest.put("winRate", trades.isEmpty() ? 0.0 : round2(100.0 * wins / trades.size()));
        digest.put("dbNetPnL", round2(net));
        digest.put("bySource", table(bySource));
        digest.put("byExitReason", table(byExit));
        digest.put("bySymbol", table(bySymbol));
        digest.put("scalpTrades", scalpTrades);
        return net;
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** Real signal source from entry_reason ("MACD | MTF Direct Buy | regime=..."), SCALP for scalps. */
    static String sourceOf(TradeRow t) {
        if ("SCALP".equals(t.strategy())) return "SCALP";
        String r = t.entryReason();
        if (r != null) {
            String[] parts = r.split("\\|");
            if (parts.length > 1 && !parts[1].trim().startsWith("regime=")) return parts[1].trim();
        }
        return "unattributed";
    }

    private static void add(Map<String, double[]> m, String key, double pnl) {
        double[] v = m.computeIfAbsent(key, k -> new double[3]);
        v[0] += 1; if (pnl > 0) v[1] += 1; v[2] += pnl;
    }

    private static Map<String, Map<String, Object>> table(Map<String, double[]> m) {
        var out = new LinkedHashMap<String, Map<String, Object>>();
        m.forEach((k, v) -> {
            var row = new LinkedHashMap<String, Object>();
            row.put("n", (int) v[0]);
            row.put("wins", (int) v[1]);
            row.put("net", round2(v[2]));
            out.put(k, row);
        });
        return out;
    }

    static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
}

