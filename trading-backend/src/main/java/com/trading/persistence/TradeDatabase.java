package com.trading.persistence;

import com.trading.config.TradingConfig;
import com.trading.risk.CircuitBreakerState.TripReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.time.Instant;
import java.util.concurrent.locks.StampedLock;

/**
 * SQLite database for persisting trade history.
 * Modernized with Java 23 concurrency primitives (StampedLock) for production-grade performance.
 * 
 * Thread-Safety: Uses StampedLock with optimistic reads for high-throughput read operations
 * and write locks for mutations. This is significantly faster than synchronized methods.
 */
public class TradeDatabase implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(TradeDatabase.class);

    private final Connection connection;
    private final StampedLock lock = new StampedLock();

    /** Resolves the DB path: uses DATA_DIR env var if set, otherwise current directory. */
    private static String resolveDbPath() {
        String dataDir = System.getenv("DATA_DIR");
        if (dataDir != null && !dataDir.isBlank()) {
            java.io.File dir = new java.io.File(dataDir);
            if (!dir.exists()) dir.mkdirs();
            return dataDir + "/trades.db";
        }
        return "trades.db";
    }

    public TradeDatabase() {
        this(resolveDbPath());
    }
    
    // A dedicated SQLite reservation excludes other processes without locking trades.db.
    // No checkpoint data is stored in the lock file. SQLite releases it on process death.
    private final String riskLockUrl;
    private Connection riskReservation;
    private final java.util.Map<String,String> riskOwners = new java.util.HashMap<>();

    public boolean reserveRiskWriter(String account, String writer) {
        long stamp = lock.writeLock();
        try {
            if (connection.isClosed()) throw new IllegalStateException("Closed risk store");
            if (riskReservation == null) {
                Connection candidate = DriverManager.getConnection(riskLockUrl);
                try {
                    try (var stmt = candidate.createStatement()) {
                        stmt.execute("PRAGMA busy_timeout=0");
                        stmt.execute("BEGIN IMMEDIATE");
                    }
                    riskReservation = candidate;
                } catch (SQLException failure) {
                    candidate.close();
                    if (failure.getErrorCode() == 5) return false; // SQLITE_BUSY
                    throw failure;
                }
            }
            return writer.equals(riskOwners.computeIfAbsent(account, ignored -> writer));
        } catch (SQLException failure) {
            throw new IllegalStateException("Risk ownership unavailable", failure);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    private static String reservationUrl(Connection db, String requestedPath) throws SQLException {
        if (":memory:".equals(requestedPath)) return "jdbc:sqlite::memory:";
        // Use SQLite's opened file, not the caller's alias or a possibly retargeted symlink.
        try (var stmt = db.createStatement(); var rows = stmt.executeQuery("PRAGMA database_list")) {
            while (rows.next()) {
                if (!"main".equals(rows.getString("name"))) continue;
                String file = rows.getString("file");
                if (file == null || file.isBlank()) break;
                var path = java.nio.file.Path.of(file).toRealPath();
                // Hard links do not share a canonical path or a SQLite journal name.
                if (!Integer.valueOf(1).equals(java.nio.file.Files.getAttribute(path, "unix:nlink"))) {
                    throw new SQLException("Unsafe risk store with multiple links");
                }
                return "jdbc:sqlite:" + path + ".risk-lock";
            }
        } catch (java.io.IOException e) {
            throw new SQLException("Cannot resolve risk store", e);
        }
        throw new SQLException("Missing main database path");
    }

    public TradeDatabase(String dbPath) {
        String dbUrl = "jdbc:sqlite:" + dbPath;
        try {
            connection = DriverManager.getConnection(dbUrl);
            try {
                riskLockUrl = reservationUrl(connection, dbPath);
                createTables();
                // Retain historical rows on disk. Unscoped reads must not mix the retired
                // account into live metrics, cooldowns, day-trade counts or exports.
                // Preserve NULL and unfamiliar identities for investigation.
                try (var statement = connection.createStatement()) {
                    statement.execute("CREATE TEMP VIEW active_trades AS SELECT * FROM main.trades "
                            + "WHERE lower(trim(broker)) IS NOT 'tradier'");
                }
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.close();
                } catch (SQLException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
            logger.info("Trade database initialized: {} with StampedLock concurrency", dbPath);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize database", e);
        }
    }

    /** Store a newly observed trip and return this account's first committed trip for the session. */
    public java.util.Optional<TripReason> syncSessionTrip(String broker, String accountId,
            java.time.LocalDate date, TripReason current) {
        var session = new SessionTripStore.Session(broker.toLowerCase(java.util.Locale.ROOT), accountId, date);
        long stamp = lock.writeLock();
        try {
            if (current != null && current != TripReason.EQUITY_UNAVAILABLE) {
                SessionTripStore.latch(connection, session, new SessionTripStore.Trip(current, Instant.now()));
            }
            return SessionTripStore.load(connection, session).map(SessionTripStore.Trip::reason);
        } catch (SQLException e) {
            throw new IllegalStateException("Session trip persistence unavailable", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public record OwnedCheckpoint(SessionRiskCheckpoint state, String writer) {}

    public boolean claimRiskCheckpoint(String account, java.time.LocalDate day, OwnedCheckpoint prior,
                                       String writer, double low) {
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement("""
                UPDATE session_risk_checkpoints SET writer=?, low=min(low,?)
                WHERE broker='alpaca' AND account=? AND day=? AND writer=? AND baseline=? AND low=? AND losses=?
                """)) {
            stmt.setString(1, writer);
            stmt.setDouble(2, low);
            stmt.setString(3, account);
            stmt.setString(4, day.toString());
            stmt.setString(5, prior.writer());
            stmt.setDouble(6, prior.state().baseline());
            stmt.setDouble(7, prior.state().low());
            stmt.setInt(8, prior.state().losses());
            if (stmt.executeUpdate() == 1) return true;
            // A stale snapshot cannot be retried. Preserve unrelated accounts on this connection.
            if (riskOwners.remove(account, writer) && riskOwners.isEmpty() && riskReservation != null) {
                riskReservation.close();
                riskReservation = null;
            }
            return false;
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot claim session checkpoint", failure);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public java.util.Optional<SessionRiskCheckpoint> loadRiskCheckpoint(String broker, String account,
            java.time.LocalDate date) {
        return loadOwnedCheckpoint(broker, account, date).map(OwnedCheckpoint::state);
    }

    public java.util.Optional<OwnedCheckpoint> loadOwnedCheckpoint(String broker, String account,
            java.time.LocalDate date) {
        long stamp = lock.readLock();
        try (var stmt = connection.prepareStatement("""
                SELECT baseline, low, losses, writer FROM session_risk_checkpoints
                WHERE broker = ? AND account = ? AND day = ?
                """)) {
            stmt.setString(1, broker);
            stmt.setString(2, account);
            stmt.setString(3, date.toString());
            try (var rows = stmt.executeQuery()) {
                if (!rows.next()) return java.util.Optional.empty();
                return java.util.Optional.of(new OwnedCheckpoint(new SessionRiskCheckpoint(rows.getDouble(1), rows.getDouble(2), rows.getInt(3)), rows.getString(4)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read session risk checkpoint", e);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /** Insert only. Never replace an existing baseline, trip, or evidence of trading. */
    public boolean insertIdleRiskCheckpoint(String account, java.time.LocalDate day, String writer, double equity) {
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement("""
                INSERT INTO session_risk_checkpoints (broker, account, day, baseline, low, losses, writer)
                SELECT 'alpaca', ?, ?, ?, ?, 0, ?
                WHERE NOT EXISTS (SELECT 1 FROM session_risk_trips WHERE broker='alpaca' AND trading_date=?)
                  AND NOT EXISTS (SELECT 1 FROM session_risk_checkpoints WHERE broker='alpaca' AND day=?)
                  AND NOT EXISTS (SELECT 1 FROM active_trades WHERE
                        status IS NULL OR status NOT IN ('CLOSED','CANCELLED')
                        OR julianday(entry_time) IS NULL OR julianday(entry_time)>=julianday(?)
                        OR (exit_time IS NOT NULL AND (julianday(exit_time) IS NULL OR julianday(exit_time)>=julianday(?))))
                  AND NOT EXISTS (SELECT 1 FROM broker_entry_intents WHERE broker='alpaca' COLLATE NOCASE
                        AND (julianday(updated_at) IS NULL OR julianday(updated_at)>=julianday(?)))
                  AND NOT EXISTS (SELECT 1 FROM broker_exit_intents WHERE broker='alpaca' COLLATE NOCASE
                        AND (julianday(created_at) IS NULL OR julianday(created_at)>=julianday(?)))
                  AND NOT EXISTS (SELECT 1 FROM urgent_exit_incidents WHERE broker='alpaca' COLLATE NOCASE)
                  AND NOT EXISTS (SELECT 1 FROM protected_exit_amendments a
                      LEFT JOIN trades t ON t.id=a.lot_id WHERE t.id IS NULL OR t.status IS NOT 'CLOSED')
                """)) {
            if (!writer.equals(riskOwners.get(account)) || !Double.isFinite(equity) || equity <= 0) return false;
            String midnight = day.atStartOfDay(java.time.ZoneId.of("America/New_York")).toInstant().toString();
            stmt.setString(1, account);
            stmt.setString(2, day.toString());
            stmt.setDouble(3, equity);
            stmt.setDouble(4, equity);
            stmt.setString(5, writer);
            stmt.setString(6, day.toString());
            stmt.setString(7, day.toString());
            for (int i = 8; i <= 11; i++) stmt.setString(i, midnight);
            return stmt.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Idle session checkpoint unavailable", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public void saveRiskCheckpoint(String broker, String account, java.time.LocalDate date, String writer, SessionRiskCheckpoint state) {
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement("""
                INSERT INTO session_risk_checkpoints (broker, account, day, baseline, low, losses, writer)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(broker, account, day) DO UPDATE SET low = min(low, excluded.low), losses = excluded.losses
                WHERE baseline = excluded.baseline AND writer = excluded.writer
                """)) {
            stmt.setString(1, broker);
            stmt.setString(2, account);
            stmt.setString(3, date.toString());
            stmt.setDouble(4, state.baseline());
            stmt.setDouble(5, state.low());
            stmt.setInt(6, state.losses());
            stmt.setString(7, writer);
            if (stmt.executeUpdate() != 1) throw new IllegalStateException("Session baseline or checkpoint owner changed");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot save session risk checkpoint", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    private void createTables() throws SQLException {
        String createSql = """
            CREATE TABLE IF NOT EXISTS trades (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                symbol TEXT NOT NULL,
                strategy TEXT,
                profile TEXT,
                broker TEXT DEFAULT 'alpaca',
                entry_time TEXT NOT NULL,
                exit_time TEXT,
                entry_price REAL NOT NULL,
                exit_price REAL,
                quantity REAL NOT NULL,
                pnl REAL,
                status TEXT NOT NULL,
                stop_loss REAL,
                take_profit REAL,
                created_at TEXT DEFAULT CURRENT_TIMESTAMP
            )
            """;

        // Create table and base index (symbol+status always exists)
        long stamp = lock.writeLock();
        try (var stmt = connection.createStatement()) {
            stmt.execute(createSql);
            SessionTripStore.initialize(connection);
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS session_risk_checkpoints (
                    broker TEXT NOT NULL, account TEXT NOT NULL, day TEXT NOT NULL,
                    baseline REAL NOT NULL CHECK(baseline > 0), low REAL NOT NULL CHECK(low > 0 AND low <= baseline),
                    losses INTEGER NOT NULL CHECK(losses >= 0), writer TEXT NOT NULL, PRIMARY KEY(broker, account, day)
                ) STRICT
                """);
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS protected_exit_amendments (
                    lot_id INTEGER PRIMARY KEY, parent_id TEXT NOT NULL, take_profit_id TEXT NOT NULL,
                    stop_id TEXT NOT NULL, client_id TEXT NOT NULL UNIQUE, replacement_id TEXT,
                    target_price TEXT NOT NULL, root_take_profit_id TEXT)
                """);
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS urgent_exit_incidents (
                    broker TEXT NOT NULL, symbol TEXT NOT NULL, first_failed_ms INTEGER NOT NULL,
                    reason TEXT NOT NULL, PRIMARY KEY (broker, symbol)
                )
                """);
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS evaluation_buckets (
                    bucket_start INTEGER NOT NULL, broker TEXT NOT NULL, profile TEXT NOT NULL,
                    completed INTEGER NOT NULL, failed INTEGER NOT NULL, evaluated INTEGER NOT NULL,
                    holds INTEGER NOT NULL, data_skips INTEGER NOT NULL, stale_bars INTEGER NOT NULL,
                    symbol_errors INTEGER NOT NULL, last_completed_ms INTEGER,
                    PRIMARY KEY (bucket_start, broker, profile)
                ) WITHOUT ROWID
                """);
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS scan_details (
                    ended_ms INTEGER NOT NULL, broker TEXT NOT NULL, profile TEXT NOT NULL,
                    buys INTEGER NOT NULL, sells INTEGER NOT NULL, attempts INTEGER NOT NULL,
                    outcome TEXT NOT NULL, reasons TEXT NOT NULL
                )
                """);
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_scan_time ON scan_details(ended_ms)");
            stmt.execute("""
                CREATE INDEX IF NOT EXISTS idx_symbol_status
                ON trades(symbol, status)
                """);
        } finally {
            lock.unlockWrite(stamp);
        }

        // Additive migrations — safe to re-run on existing DBs (duplicate-column errors ignored)
        runMigration("ALTER TABLE protected_exit_amendments ADD COLUMN root_take_profit_id TEXT",
            "Add original limit order anchor to protected exit amendments");
        runMigration("ALTER TABLE urgent_exit_incidents ADD COLUMN generation TEXT NOT NULL DEFAULT ''",
            "Add generation to urgent exit incidents");
        runMigration("ALTER TABLE trades ADD COLUMN profile TEXT",
            "Schema migration: Added 'profile' column");
        runMigration("ALTER TABLE trades ADD COLUMN broker TEXT DEFAULT 'alpaca'",
            "Schema migration: Added 'broker' column (existing rows default to 'alpaca')");

        // Broker index must be created AFTER the broker column migration above
        runMigration("CREATE INDEX IF NOT EXISTS idx_broker_status ON trades(broker, status)",
            "Schema migration: Added idx_broker_status index");

        runMigration("ALTER TABLE trades ADD COLUMN partial_exits_executed INTEGER DEFAULT 0",
            "Schema migration: Added 'partial_exits_executed' column (bitmask of partial-exit levels fired)");

        // Partial-exit proceeds. closeTrade() used to price the WHOLE original lot at the final exit
        // price, so a trade that scaled out (or ran a "winner runner" half) was booked as if every
        // share sold at the last price — the 2026-09-21 review measured DB +$4.84 vs broker +$2.35.
        runMigration("ALTER TABLE trades ADD COLUMN partial_qty_sold REAL DEFAULT 0",
            "Schema migration: Added 'partial_qty_sold' column (shares already sold via partial exits)");
        runMigration("ALTER TABLE trades ADD COLUMN partial_pnl REAL DEFAULT 0",
            "Schema migration: Added 'partial_pnl' column (realized P&L of partial exits)");

        // Market-context columns recorded at entry — enables regime-conditioned win-rate analysis.
        runMigration("ALTER TABLE trades ADD COLUMN regime TEXT",
            "Schema migration: Added 'regime' column (market regime at entry time)");
        runMigration("ALTER TABLE trades ADD COLUMN vix_at_entry REAL",
            "Schema migration: Added 'vix_at_entry' column");
        runMigration("ALTER TABLE trades ADD COLUMN breadth_at_entry REAL",
            "Schema migration: Added 'breadth_at_entry' column (% sectors advancing at entry)");
        runMigration("ALTER TABLE trades ADD COLUMN entry_reason TEXT",
            "Schema migration: Added 'entry_reason' column (signal description at entry)");
        runMigration("ALTER TABLE trades ADD COLUMN exit_reason TEXT",
            "Schema migration: Added 'exit_reason' column (stop_loss|take_profit|eod_cleanup|etc)");

        // blocked_entries: persisted log of every rejected entry with the filter reason.
        // 30-day TTL — pruned at startup. Answers "what did the bot NOT trade and why?"
        runMigration("""
            CREATE TABLE IF NOT EXISTS blocked_entries (
                id       INTEGER PRIMARY KEY AUTOINCREMENT,
                ts       TEXT    NOT NULL DEFAULT (datetime('now')),
                symbol   TEXT    NOT NULL,
                profile  TEXT,
                reason   TEXT    NOT NULL,
                price    REAL,
                regime   TEXT,
                vix      REAL
            )""",
            "Schema migration: Added blocked_entries table");
        runMigration("CREATE INDEX IF NOT EXISTS idx_blocked_ts ON blocked_entries(ts)",
            "Schema migration: Added idx_blocked_ts index");

        // system_events: 2026-11-17 -- a day (Nov 16) with near-zero trading activity could not be
        // diagnosed after the fact because HeartbeatMonitor's pause/resume state was in-memory
        // only, and Fly's log buffer holds roughly the last 40 minutes. This persists exactly the
        // kind of event that currently only reaches a websocket broadcast or a log line --
        // heartbeat pause/resume, and anything else worth being able to look back on later.
        // 30-day TTL, same as blocked_entries.
        runMigration("""
            CREATE TABLE IF NOT EXISTS system_events (
                id       INTEGER PRIMARY KEY AUTOINCREMENT,
                ts       TEXT    NOT NULL DEFAULT (datetime('now')),
                category TEXT    NOT NULL,
                detail   TEXT
            )""",
            "Schema migration: Added system_events table");
        runMigration("CREATE INDEX IF NOT EXISTS idx_system_events_ts ON system_events(ts)",
            "Schema migration: Added idx_system_events_ts index");

        // daily_summary: one row per trading day — permanent record, never pruned.
        runMigration("""
            CREATE TABLE IF NOT EXISTS daily_summary (
                date           TEXT PRIMARY KEY,
                trades         INTEGER DEFAULT 0,
                wins           INTEGER DEFAULT 0,
                losses         INTEGER DEFAULT 0,
                net_pnl        REAL    DEFAULT 0,
                regime         TEXT,
                vix_open       REAL,
                blocked_count  INTEGER DEFAULT 0,
                notes          TEXT
            )""",
            "Schema migration: Added daily_summary table");

        // regime_log: timestamp of every regime change with confidence and context.
        // 60-day TTL — pruned at startup.
        runMigration("""
            CREATE TABLE IF NOT EXISTS regime_log (
                id             INTEGER PRIMARY KEY AUTOINCREMENT,
                ts             TEXT    NOT NULL DEFAULT (datetime('now')),
                regime         TEXT    NOT NULL,
                confidence     REAL,
                breadth        REAL,
                trend          TEXT,
                volume_profile TEXT
            )""",
            "Schema migration: Added regime_log table");
        runMigration("CREATE INDEX IF NOT EXISTS idx_regime_ts ON regime_log(ts)",
            "Schema migration: Added idx_regime_ts index");

        runMigration("""
            CREATE TABLE IF NOT EXISTS broker_entry_intents (
                broker TEXT NOT NULL,
                symbol TEXT NOT NULL,
                client_order_id TEXT NOT NULL UNIQUE,
                state TEXT NOT NULL,
                created_at TEXT NOT NULL DEFAULT (datetime('now')),
                updated_at TEXT NOT NULL DEFAULT (datetime('now')),
                PRIMARY KEY (broker, symbol)
            )""", "P0: restart-safe broker entry intents");

        runMigration("""
            CREATE TABLE IF NOT EXISTS broker_exit_intents (
                broker TEXT NOT NULL,
                symbol TEXT NOT NULL,
                client_order_id TEXT NOT NULL UNIQUE,
                quantity REAL NOT NULL,
                state TEXT NOT NULL,
                created_at TEXT NOT NULL DEFAULT (datetime('now')),
                PRIMARY KEY (broker, symbol)
            )""", "P0: restart-safe broker sell intents");

        runMigration("ALTER TABLE trades ADD COLUMN entry_client_order_id TEXT",
            "Persist broker entry identity on the actual lot");
        runMigration("ALTER TABLE broker_exit_intents ADD COLUMN trade_id INTEGER",
            "Bind durable exits to the open lot at claim time");
        runMigration("ALTER TABLE broker_exit_intents ADD COLUMN observed_fill_qty REAL NOT NULL DEFAULT 0",
            "Track cumulative partial SELL volume");
        runMigration("ALTER TABLE broker_exit_intents ADD COLUMN observed_fill_avg_price REAL",
            "Track the broker average for cumulative partial SELL volume");
        runMigration("ALTER TABLE trades ADD COLUMN observed_take_profit_id TEXT",
            "Bind an observed partial take-profit to its broker order");
        runMigration("ALTER TABLE trades ADD COLUMN observed_take_profit_qty REAL NOT NULL DEFAULT 0",
            "Persist the cumulative observed take-profit quantity");
        runMigration("ALTER TABLE trades ADD COLUMN observed_take_profit_avg_price REAL",
            "Persist the cumulative observed take-profit average price");
        runMigration("ALTER TABLE broker_entry_intents ADD COLUMN intended_qty REAL",
            "P0: persist intended entry quantity");
        runMigration("ALTER TABLE broker_entry_intents ADD COLUMN intended_stop REAL",
            "P0: persist original broker stop level");
        runMigration("ALTER TABLE broker_entry_intents ADD COLUMN intended_take_profit REAL",
            "P0: persist original broker take-profit level");
        runMigration("ALTER TABLE broker_entry_intents ADD COLUMN intended_etf_band TEXT",
            "Persist ETF classification before BUY submission");
        runMigration("ALTER TABLE trades ADD COLUMN entry_etf_band TEXT",
            "Persist ETF classification with exact entry identity");
        runMigration("ALTER TABLE trades ADD COLUMN entry_broker_order_id TEXT",
            "Bind recovered cumulative BUY fills to broker order identity");
        runMigration("ALTER TABLE trades ADD COLUMN entry_fill_pending INTEGER NOT NULL DEFAULT 0",
            "Distinguish a recovered active partial BUY from a finalized lot");

        // Prune old observability data on startup so the volume doesn't grow unbounded.
        pruneOldObservabilityData();

        // bot_state: lightweight key-value store for in-memory state that must survive restarts.
        // Covers: post-loss cooldowns, consecutive-loss counts, circuit-breaker drawdown.
        // Keys use namespaced prefixes: "cooldown:{symbol}", "consec_sl:{symbol}", "circuit:{broker}"
        runMigration("""
            CREATE TABLE IF NOT EXISTS bot_state (
                key   TEXT PRIMARY KEY,
                value TEXT NOT NULL,
                updated_at TEXT DEFAULT (datetime('now'))
            )""",
            "Schema migration: Added bot_state table for restart-safe in-memory state");
    }

    /**
     * Execute a DDL migration statement safely, ignoring "duplicate column name" errors
     * (which mean the column already exists) and logging warnings for other failures.
     */
    private void runMigration(String ddl, String description) {
        long stamp = lock.writeLock();
        try (var stmt = connection.createStatement()) {
            stmt.execute(ddl);
            logger.info("{}", description);
        } catch (SQLException e) {
            if (e.getMessage() != null && e.getMessage().contains("duplicate column name")) {
                // Expected: column already exists — silently ignore
            } else {
                logger.warn("Migration '{}' failed (non-fatal): {}", description, e.getMessage());
            }
        } finally {
            lock.unlockWrite(stamp);
        }
    }
    
    /**
     * Record a new trade with write lock.
     * Modern approach: explicit lock management with try-finally.
     */
    public void recordTrade(String symbol, String strategy, String profile, String broker,
                           Instant entryTime, double entryPrice, double quantity,
                           double stopLoss, double takeProfit) {
        String sql = """
            INSERT INTO trades (symbol, strategy, profile, broker, entry_time, entry_price, quantity, status, stop_loss, take_profit)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)
            """;

        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            stmt.setString(2, strategy);
            stmt.setString(3, profile);
            stmt.setString(4, broker);
            stmt.setString(5, entryTime.toString());
            stmt.setDouble(6, entryPrice);
            stmt.setDouble(7, quantity);
            stmt.setDouble(8, stopLoss);
            stmt.setDouble(9, takeProfit);
            stmt.executeUpdate();

            // Structured logging (Phase 4)
            logger.atInfo()
                .addKeyValue("symbol", symbol)
                .addKeyValue("profile", profile)
                .addKeyValue("broker", broker)
                .addKeyValue("price", entryPrice)
                .addKeyValue("quantity", quantity)
                .log("Trade recorded");

        } catch (SQLException e) {
            logger.error("Failed to record trade for {}", symbol, e);
            throw new RuntimeException("Database write failed", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }
    
    /**
     * Record a trade with full market context — regime, VIX, breadth — for adaptive learning.
     * Call this from handleBuy() instead of the base recordTrade() so the bot can
     * query win rates conditioned on the market environment that was present at entry.
     */
    public void recordTradeWithContext(String symbol, String strategy, String profile, String broker,
                                       Instant entryTime, double entryPrice, double quantity,
                                       double stopLoss, double takeProfit,
                                       String regime, double vixAtEntry, double breadthAtEntry) {
        recordTradeWithContext(symbol, strategy, profile, broker, entryTime, entryPrice, quantity, stopLoss,
                takeProfit, regime, vixAtEntry, breadthAtEntry, null);
    }

    public void recordTradeWithContext(String symbol, String strategy, String profile, String broker,
                                       Instant entryTime, double entryPrice, double quantity,
                                       double stopLoss, double takeProfit, String regime,
                                       double vixAtEntry, double breadthAtEntry, String entryClientOrderId) {
        String sql = """
            INSERT INTO trades (symbol, strategy, profile, broker, entry_time, entry_price, quantity,
                                status, stop_loss, take_profit, regime, vix_at_entry, breadth_at_entry,
                                entry_client_order_id, entry_etf_band)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, ?, ?, ?, ?,
                    (SELECT intended_etf_band FROM broker_entry_intents
                     WHERE broker=? AND symbol=? AND client_order_id=?))
            """;
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            stmt.setString(2, strategy);
            stmt.setString(3, profile);
            stmt.setString(4, broker);
            stmt.setString(5, entryTime.toString());
            stmt.setDouble(6, entryPrice);
            stmt.setDouble(7, quantity);
            stmt.setDouble(8, stopLoss);
            stmt.setDouble(9, takeProfit);
            stmt.setString(10, regime);
            stmt.setDouble(11, vixAtEntry);
            stmt.setDouble(12, breadthAtEntry);
            stmt.setString(13, entryClientOrderId);
            stmt.setString(14, broker);
            stmt.setString(15, symbol);
            stmt.setString(16, entryClientOrderId);
            stmt.executeUpdate();
            logger.atInfo()
                .addKeyValue("symbol", symbol)
                .addKeyValue("regime", regime)
                .addKeyValue("vix", vixAtEntry)
                .addKeyValue("breadth", breadthAtEntry)
                .log("Trade recorded with market context");
            return;
        } catch (SQLException e) {
            logger.error("Failed to record trade with context for {}", symbol, e);
            if (entryClientOrderId != null) throw new IllegalStateException("Cannot persist trade and its entry identity", e);
        } finally {
            lock.unlockWrite(stamp);
        }
        recordTrade(symbol, strategy, profile, broker, entryTime, entryPrice, quantity, stopLoss, takeProfit);
    }

    /**
     * Simplified recordTrade for testing - records a trade with minimal parameters.
     * Uses configured stop-loss and take-profit percentages.
     * @param symbol Stock symbol
     * @param quantity Number of shares
     * @param price Entry price
     * @param side "buy" or "sell"
     * @param date Trade date
     */
    public void recordTrade(String symbol, double quantity, double price, String side, java.time.LocalDate date) {
        Instant entryTime = date.atStartOfDay(java.time.ZoneId.of("America/New_York")).toInstant();
        
        // Use configured values from TradingConfig
        TradingConfig config = TradingConfig.getInstance();
        double stopLoss = price * (1.0 - config.getStopLossDecimal());
        double takeProfit = price * (1.0 + config.getTakeProfitDecimal());
        
        if ("sell".equalsIgnoreCase(side)) {
            // For sells, we need to get the entry price from the open trade to calculate actual PnL
            double entryPrice = getOpenTradeEntryPrice(symbol);
            double actualPnL = (price - entryPrice) * quantity; // Correct PnL calculation
            closeTrade(symbol, entryTime, price, actualPnL, "test");
        } else {
            // For buys, record new trade
            recordTrade(symbol, "TEST", "test", "test", entryTime, price, quantity, stopLoss, takeProfit);
        }
    }
    
    /**
     * Get entry price for the most recent open trade of a symbol.
     */
    private double getOpenTradeEntryPrice(String symbol) {
        String sql = "SELECT entry_price FROM active_trades WHERE symbol = ? AND status = 'OPEN' ORDER BY entry_time DESC LIMIT 1";
        long stamp = lock.tryOptimisticRead();
        
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            var rs = stmt.executeQuery();
            if (rs.next()) {
                double price = rs.getDouble("entry_price");
                if (lock.validate(stamp)) {
                    return price;
                }
                // Retry with read lock if optimistic read failed
                stamp = lock.readLock();
                try {
                    rs = stmt.executeQuery();
                    if (rs.next()) {
                        return rs.getDouble("entry_price");
                    }
                } finally {
                    lock.unlockRead(stamp);
                }
            }
        } catch (SQLException e) {
            logger.error("Failed to get entry price for {}: {}", symbol, e.getMessage());
        }
        return 0.0; // Default if no open trade found
    }
    
    /**
     * Returns true if there is already an OPEN trade record for this symbol.
     * Used during startup reconciliation to avoid double-inserting existing positions.
     */
    public boolean hasOpenTrade(String symbol, String broker) {
        String sql = "SELECT COUNT(*) as cnt FROM trades WHERE symbol = ? AND broker = ? AND status = 'OPEN'";
        long stamp = lock.tryOptimisticRead();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            stmt.setString(2, broker);
            try (var rs = stmt.executeQuery()) {
                int count = rs.next() ? rs.getInt("cnt") : 0;
                if (lock.validate(stamp)) return count > 0;
            }
        } catch (SQLException e) {
            logger.debug("hasOpenTrade query failed for {}: {}", symbol, e.getMessage());
        }
        // Fallback with read lock
        stamp = lock.readLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            stmt.setString(2, broker);
            try (var rs = stmt.executeQuery()) {
                return rs.next() && rs.getInt("cnt") > 0;
            }
        } catch (SQLException e) {
            logger.error("hasOpenTrade fallback failed for {}: {}", symbol, e.getMessage());
            return false;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /**
     * Returns true if a CLOSED trade for this symbol/broker exists with an exit_time
     * within {@code withinMillis} milliseconds of now.
     * Used to suppress orphan registration during broker settlement lag (T+0 to T+1 window):
     * when a position was just closed the broker may still report the shares as held.
     */
    public boolean wasRecentlyClosed(String symbol, String broker, long withinMillis) {
        String sql = "SELECT COUNT(*) as cnt FROM trades WHERE symbol = ? AND broker = ? " +
                     "AND status = 'CLOSED' AND exit_time >= ?";
        java.time.Instant cutoff = java.time.Instant.now().minusMillis(withinMillis);
        long stamp = lock.tryOptimisticRead();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            stmt.setString(2, broker);
            stmt.setString(3, cutoff.toString());
            try (var rs = stmt.executeQuery()) {
                int count = rs.next() ? rs.getInt("cnt") : 0;
                if (lock.validate(stamp)) return count > 0;
            }
        } catch (SQLException e) {
            logger.debug("wasRecentlyClosed optimistic query failed for {}: {}", symbol, e.getMessage());
        }
        // Fallback with read lock
        stamp = lock.readLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            stmt.setString(2, broker);
            stmt.setString(3, cutoff.toString());
            try (var rs = stmt.executeQuery()) {
                return rs.next() && rs.getInt("cnt") > 0;
            }
        } catch (SQLException e) {
            logger.error("wasRecentlyClosed fallback failed for {}: {}", symbol, e.getMessage());
            return false;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /**
     * Count OPEN trades for a symbol/broker combination.
     * Used to enforce the per-symbol entry cap.
     */
    public int countOpenTrades(String symbol, String broker) {
        String sql = "SELECT COUNT(*) as cnt FROM trades WHERE symbol = ? AND broker = ? AND status = 'OPEN'";
        long stamp = lock.tryOptimisticRead();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            stmt.setString(2, broker);
            try (var rs = stmt.executeQuery()) {
                int count = rs.next() ? rs.getInt("cnt") : 0;
                if (lock.validate(stamp)) return count;
            }
        } catch (SQLException e) {
            logger.debug("countOpenTrades failed for {}: {}", symbol, e.getMessage());
        }
        stamp = lock.readLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            stmt.setString(2, broker);
            try (var rs = stmt.executeQuery()) {
                return rs.next() ? rs.getInt("cnt") : 0;
            }
        } catch (SQLException e) {
            logger.error("countOpenTrades fallback failed: {}", e.getMessage());
            return 0;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /** A minimal record for restoring in-memory portfolio from the database on restart. */
    public record OpenTradeRecord(String symbol, double entryPrice, double quantity,
                                   double stopLoss, double takeProfit, java.time.Instant entryTime,
                                   int partialExitsExecuted) {}

    /**
     * Update the stop-loss on the most recent OPEN trade for (symbol, broker).
     * Used to persist trailing-stop trail-ups so they survive a restart — without this,
     * a restart silently resets the position to the original entry-time stop, undoing every
     * trail-up that locked profit.
     */
    public void updateStop(String symbol, String broker, double newStopLoss) {
        String sql = """
            UPDATE trades SET stop_loss = ?
            WHERE id = (SELECT id FROM trades WHERE symbol = ? AND broker = ? AND status = 'OPEN'
                        ORDER BY entry_time DESC LIMIT 1)
            """;
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setDouble(1, newStopLoss);
            stmt.setString(2, symbol);
            stmt.setString(3, broker);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.error("updateStop failed for {} ({}): {}", symbol, broker, e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** Raise the floor on exactly one unchanged live lot. Never transfer a
     * trailing level to a reopened symbol or lower a stronger persisted stop. */
    public boolean raiseOpenLotStop(String symbol, String broker, Instant entryTime, double quantity,
                                    double expectedStop, double raisedStop) {
        if (entryTime == null || !Double.isFinite(quantity) || quantity <= 0
                || !Double.isFinite(expectedStop) || !Double.isFinite(raisedStop)
                || expectedStop <= 0 || raisedStop <= expectedStop) return false;
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement("""
                UPDATE trades SET stop_loss = ?
                WHERE symbol = ? AND broker = ? AND status = 'OPEN' AND entry_time = ?
                  AND quantity = ? AND stop_loss = ? AND take_profit > ?
                  AND (SELECT COUNT(*) FROM trades WHERE symbol = ? COLLATE NOCASE
                       AND broker = ? COLLATE NOCASE AND status='OPEN') = 1
                """)) {
            stmt.setDouble(1, raisedStop);
            stmt.setString(2, symbol);
            stmt.setString(3, broker);
            stmt.setString(4, entryTime.toString());
            stmt.setDouble(5, quantity);
            stmt.setDouble(6, expectedStop);
            stmt.setDouble(7, raisedStop);
            stmt.setString(8, symbol);
            stmt.setString(9, broker);
            return stmt.executeUpdate() == 1;
        } catch (SQLException unavailable) {
            logger.error("Unable to persist the raised floor", unavailable);
            return false;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Record the realized proceeds of a partial exit on the open lot so closeTrade() can price only
     * the REMAINING shares at the final exit and add these proceeds on top.
     */
    public void recordPartialExitFill(String symbol, String broker, double qtySold, double exitPrice) {
        if (!Double.isFinite(qtySold) || qtySold <= 0 || !Double.isFinite(exitPrice) || exitPrice <= 0) {
            logger.warn("Ignoring invalid partial exit fill for {} ({})", symbol, broker);
            return;
        }
        String sql = """
            UPDATE trades
               SET partial_qty_sold = COALESCE(partial_qty_sold, 0) + ?,
                   partial_pnl      = COALESCE(partial_pnl, 0) + (? - entry_price) * ?
             WHERE id = (SELECT id FROM trades WHERE symbol = ? AND broker = ? AND status = 'OPEN'
                         ORDER BY entry_time DESC LIMIT 1)
               AND COALESCE(partial_qty_sold, 0) + ? <= quantity
            """;
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setDouble(1, qtySold);
            stmt.setDouble(2, exitPrice);
            stmt.setDouble(3, qtySold);
            stmt.setString(4, symbol);
            stmt.setString(5, broker);
            stmt.setDouble(6, qtySold);
            if (stmt.executeUpdate() == 0) {
                logger.warn("Partial exit fill exceeds the open lot or no open lot exists for {} ({})", symbol, broker);
            }
        } catch (SQLException e) {
            logger.error("recordPartialExitFill failed for {} ({}): {}", symbol, broker, e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Re-anchor the open lot's entry price to the broker's actual average fill. The bot records the
     * decision-time quote at entry; the real market-order fill differs by slippage, and every P&L
     * figure derived from entry_price inherited that error.
     */
    public void updateEntryPrice(String symbol, String broker, double fillPrice) {
        String sql = """
            UPDATE trades SET entry_price = ?
            WHERE id = (SELECT id FROM trades WHERE symbol = ? AND broker = ? AND status = 'OPEN'
                        ORDER BY entry_time DESC LIMIT 1)
            """;
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setDouble(1, fillPrice);
            stmt.setString(2, symbol);
            stmt.setString(3, broker);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.error("updateEntryPrice failed for {} ({}): {}", symbol, broker, e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Persist the partial-exit bitmask so a restart doesn't re-fire already-executed scale-outs.
     */
    public void updatePartialExits(String symbol, String broker, int partialExitsExecuted) {
        String sql = """
            UPDATE trades SET partial_exits_executed = ?
            WHERE id = (SELECT id FROM trades WHERE symbol = ? AND broker = ? AND status = 'OPEN'
                        ORDER BY entry_time DESC LIMIT 1)
            """;
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setInt(1, partialExitsExecuted);
            stmt.setString(2, symbol);
            stmt.setString(3, broker);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.error("updatePartialExits failed for {} ({}): {}", symbol, broker, e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Return all OPEN trades for a broker so the in-memory portfolio can be restored on startup.
     * Deduplicated: if the same symbol has multiple OPEN records (shouldn't happen after fixes),
     * only the most recent entry is returned.
     */
    public java.util.List<OpenTradeRecord> getOpenTradeRecords(String broker) {
        // Use the EARLIEST OPEN record's entry_price/stop_loss/take_profit per symbol so that
        // restart recovery reconstructs the real fill price (AVG produces a fictional price
        // when multiple OPEN rows exist for the same symbol, placing stops at wrong levels).
        String sql = """
            SELECT t.symbol,
                   agg.total_qty,
                   t.entry_price                    AS avg_entry,
                   t.stop_loss                      AS min_sl,
                   t.take_profit                    AS max_tp,
                   t.entry_time                     AS last_entry,
                   COALESCE(t.partial_exits_executed, 0) AS partial_exits
            FROM trades t
            JOIN (
                SELECT symbol,
                       MIN(entry_time) AS first_entry,
                       SUM(quantity)   AS total_qty
                FROM trades
                WHERE broker = ? AND status = 'OPEN'
                GROUP BY symbol
            ) agg ON t.symbol = agg.symbol AND t.entry_time = agg.first_entry
            WHERE t.broker = ? AND t.status = 'OPEN'
            """;
        var result = new java.util.ArrayList<OpenTradeRecord>();
        long stamp = lock.readLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, broker);
            stmt.setString(2, broker);
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    var entryStr = rs.getString("last_entry");
                    java.time.Instant entryTime = entryStr != null
                        ? java.time.Instant.parse(entryStr.replace(" ", "T") + (entryStr.contains("Z") ? "" : "Z"))
                        : java.time.Instant.now();
                    result.add(new OpenTradeRecord(
                        rs.getString("symbol"),
                        rs.getDouble("avg_entry"),
                        rs.getDouble("total_qty"),
                        rs.getDouble("min_sl"),
                        rs.getDouble("max_tp"),
                        entryTime,
                        rs.getInt("partial_exits")
                    ));
                }
            }
        } catch (SQLException e) {
            logger.error("getOpenTradeRecords failed for broker {}: {}", broker, e.getMessage());
        } finally {
            lock.unlockRead(stamp);
        }
        return result;
    }

    /**
     * Returns the N most recent CLOSED trades (ordered by exit_time DESC).
     * Used by the bot behavior win-rate calculation — avoids including OPEN trades
     * that swamp the top-10 list and make win-rate appear 0%.
     */
    public java.util.List<java.util.Map<String, Object>> getRecentClosedTrades(int limit) {
        String sql = "SELECT symbol, strategy, profile, broker, entry_time, entry_price, quantity, " +
                     "exit_time, exit_price, pnl, stop_loss, take_profit, status " +
                     "FROM active_trades WHERE status = 'CLOSED' ORDER BY exit_time DESC LIMIT ?";
        var trades = new java.util.ArrayList<java.util.Map<String, Object>>();
        long stamp = lock.readLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setInt(1, limit);
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    var trade = new java.util.HashMap<String, Object>();
                    trade.put("symbol",     rs.getString("symbol"));
                    trade.put("strategy",   rs.getString("strategy"));
                    trade.put("broker",     rs.getString("broker"));
                    trade.put("entryPrice", rs.getDouble("entry_price"));
                    trade.put("exitPrice",  rs.getDouble("exit_price"));
                    trade.put("status",     rs.getString("status"));
                    double pnlVal = rs.getDouble("pnl");
                    if (!rs.wasNull()) trade.put("pnl", pnlVal);
                    trades.add(trade);
                }
            }
        } catch (SQLException e) {
            logger.error("getRecentClosedTrades failed: {}", e.getMessage());
        } finally {
            lock.unlockRead(stamp);
        }
        return trades;
    }

    /**
     * Close a trade with write lock.
     *
     * Closes ALL OPEN rows for (symbol, broker) in one call, not just the most
     * recent. Multi-entry positions accumulate multiple OPEN rows; a single
     * full-exit sell must record P&L for each lot, otherwise the orphan-cleanup
     * sweep marks the un-closed lots as CANCELLED with $0 P&L — hiding realized
     * results from reporting.
     *
     * Per-lot P&L is recomputed from each row's own entry_price and quantity
     * against the single exitPrice; the sum equals the aggregate P&L the caller
     * would have computed from the averaged position. The {@code pnl} parameter
     * is therefore redundant but kept for signature stability.
     */
    public void closeTrade(String symbol, Instant exitTime, double exitPrice, double pnl, String broker) {
        record Lot(int id, double entryPrice, double quantity, double partialQtySold, double partialPnl) {
            /** Final-exit P&L: only the shares still held, plus proceeds already banked by partial exits. */
            double pnlAt(double exitPrice) {
                return (exitPrice - entryPrice) * Math.max(0.0, quantity - partialQtySold) + partialPnl;
            }
        }

        String selectSql = "SELECT id, entry_price, quantity, COALESCE(partial_qty_sold, 0) AS pqs, " +
                           "COALESCE(partial_pnl, 0) AS ppnl FROM trades " +
                           "WHERE symbol = ? AND broker = ? AND status = 'OPEN'";
        String updateSql = "UPDATE trades SET exit_time = ?, exit_price = ?, pnl = ?, status = 'CLOSED' WHERE id = ?";

        long stamp = lock.writeLock();
        try {
            var lots = new java.util.ArrayList<Lot>();
            try (var sel = connection.prepareStatement(selectSql)) {
                sel.setString(1, symbol);
                sel.setString(2, broker);
                try (var rs = sel.executeQuery()) {
                    while (rs.next()) {
                        lots.add(new Lot(rs.getInt("id"), rs.getDouble("entry_price"), rs.getDouble("quantity"),
                                rs.getDouble("pqs"), rs.getDouble("ppnl")));
                    }
                }
            }

            if (lots.isEmpty()) {
                logger.warn("No open trade found to close for symbol: {}", symbol);
                return;
            }

            double totalPnl = 0.0;
            try (var upd = connection.prepareStatement(updateSql)) {
                for (Lot lot : lots) {
                    double lotPnl = lot.pnlAt(exitPrice);
                    totalPnl += lotPnl;
                    upd.setString(1, exitTime.toString());
                    upd.setDouble(2, exitPrice);
                    upd.setDouble(3, lotPnl);
                    upd.setInt(4, lot.id());
                    upd.addBatch();
                }
                upd.executeBatch();
            }

            logger.atInfo()
                .addKeyValue("symbol", symbol)
                .addKeyValue("exitPrice", exitPrice)
                .addKeyValue("pnl", totalPnl)
                .addKeyValue("lots", lots.size())
                .log("Trade closed");
        } catch (SQLException e) {
            logger.error("Failed to close trade for {}", symbol, e);
            throw new RuntimeException("Database write failed", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }
    
    /**
     * Get total P&L with optimistic read.
     * This is the key advantage of StampedLock - reads don't block each other or writers.
     */
    public double getTodayPnL() {
        String sql = "SELECT COALESCE(SUM(pnl), 0) as total FROM active_trades " +
                     "WHERE status = 'CLOSED' AND DATE(exit_time) = DATE('now')";
        long stamp = lock.tryOptimisticRead();
        double result = queryDouble(sql, "total");
        if (!lock.validate(stamp)) {
            stamp = lock.readLock();
            try { result = queryDouble(sql, "total"); } finally { lock.unlockRead(stamp); }
        }
        return result;
    }

    public double getTotalPnL() {
        String sql = "SELECT COALESCE(SUM(pnl), 0) as total FROM active_trades WHERE status = 'CLOSED'";
        
        // Try optimistic read first (no lock)
        long stamp = lock.tryOptimisticRead();
        double result = queryDouble(sql, "total");
        
        // Validate optimistic read
        if (!lock.validate(stamp)) {
            // Optimistic read failed, fall back to read lock
            stamp = lock.readLock();
            try {
                result = queryDouble(sql, "total");
            } finally {
                lock.unlockRead(stamp);
            }
        }
        
        return result;
    }
    
    /**
     * Get total trades count with optimistic read.
     */
    public int getTotalTrades() {
        String sql = "SELECT COUNT(*) as count FROM active_trades WHERE status = 'CLOSED'";
        
        long stamp = lock.tryOptimisticRead();
        int result = queryInt(sql, "count");
        
        if (!lock.validate(stamp)) {
            stamp = lock.readLock();
            try {
                result = queryInt(sql, "count");
            } finally {
                lock.unlockRead(stamp);
            }
        }
        
        return result;
    }
    
    /**
     * Trade statistics record for dashboard.
     */
    public record TradeStatistics(
        int totalTrades,
        double winRate,
        double totalPnL
    ) {}
    
    /**
     * Get aggregated trade statistics for dashboard.
     */
    public TradeStatistics getTradeStatistics() {
        int total = getTotalTrades();
        double pnl = getTotalPnL();
        
        // Calculate win rate
        String winSql = "SELECT COUNT(*) as count FROM active_trades WHERE status = 'CLOSED' AND pnl > 0";
        long stamp = lock.tryOptimisticRead();
        int wins = queryInt(winSql, "count");
        
        if (!lock.validate(stamp)) {
            stamp = lock.readLock();
            try {
                wins = queryInt(winSql, "count");
            } finally {
                lock.unlockRead(stamp);
            }
        }
        
        double winRate = total > 0 ? (double) wins / total : 0.0;
        
        return new TradeStatistics(total, winRate, pnl);
    }
    
    /**
     * Symbol-specific statistics for position sizing.
     */
    public record SymbolStatistics(
        int totalTrades,
        double winRate,
        double avgWin,
        double avgLoss
    ) {}
    
    /**
     * Get statistics for a specific symbol.
     */
    public SymbolStatistics getSymbolStatistics(String symbol) {
        String totalSql = "SELECT COUNT(*) as count FROM active_trades WHERE symbol = ? AND status = 'CLOSED'";
        String winSql = "SELECT COUNT(*) as count FROM active_trades WHERE symbol = ? AND status = 'CLOSED' AND pnl > 0";
        String avgWinSql = "SELECT AVG(pnl) as avg FROM active_trades WHERE symbol = ? AND status = 'CLOSED' AND pnl > 0";
        String avgLossSql = "SELECT AVG(ABS(pnl)) as avg FROM active_trades WHERE symbol = ? AND status = 'CLOSED' AND pnl < 0";
        
        long stamp = lock.readLock();
        try {
            // Get total trades
            int total = 0;
            try (var stmt = connection.prepareStatement(totalSql)) {
                stmt.setString(1, symbol);
                var rs = stmt.executeQuery();
                if (rs.next()) {
                    total = rs.getInt("count");
                }
            }
            
            if (total == 0) {
                return null; // No trades for this symbol
            }
            
            // Get wins
            int wins = 0;
            try (var stmt = connection.prepareStatement(winSql)) {
                stmt.setString(1, symbol);
                var rs = stmt.executeQuery();
                if (rs.next()) {
                    wins = rs.getInt("count");
                }
            }
            
            // Get average win
            double avgWin = 0.0;
            try (var stmt = connection.prepareStatement(avgWinSql)) {
                stmt.setString(1, symbol);
                var rs = stmt.executeQuery();
                if (rs.next()) {
                    avgWin = rs.getDouble("avg");
                }
            }
            
            // Get average loss
            double avgLoss = 0.0;
            try (var stmt = connection.prepareStatement(avgLossSql)) {
                stmt.setString(1, symbol);
                var rs = stmt.executeQuery();
                if (rs.next()) {
                    avgLoss = rs.getDouble("avg");
                }
            }
            
            double winRate = (double) wins / total;
            return new SymbolStatistics(total, winRate, avgWin, avgLoss);
            
        } catch (SQLException e) {
            logger.error("Failed to get symbol statistics for {}", symbol, e);
            return null;
        } finally {
            lock.unlockRead(stamp);
        }
    }
    
    /**
     * Regime-conditioned symbol statistics — narrows the win-rate to the specific
     * market environment (WEAK_BEAR, STRONG_BULL, etc.) so adaptive gates can
     * compare apples-to-apples instead of averaging across all regimes.
     * Returns null if fewer than {@code minSamples} trades exist for this symbol+regime pair.
     */
    public SymbolStatistics getSymbolStatistics(String symbol, String regime) {
        return getSymbolStatistics(symbol, regime, 0);
    }

    public SymbolStatistics getSymbolStatistics(String symbol, String regime, int minSamples) {
        String totalSql = "SELECT COUNT(*) as count FROM active_trades WHERE symbol=? AND regime=? AND status='CLOSED'";
        String winSql   = "SELECT COUNT(*) as count FROM active_trades WHERE symbol=? AND regime=? AND status='CLOSED' AND pnl>0";
        String avgWinSql  = "SELECT AVG(pnl) FROM active_trades WHERE symbol=? AND regime=? AND status='CLOSED' AND pnl>0";
        String avgLossSql = "SELECT AVG(ABS(pnl)) FROM active_trades WHERE symbol=? AND regime=? AND status='CLOSED' AND pnl<0";

        long stamp = lock.readLock();
        try {
            int total = 0;
            try (var stmt = connection.prepareStatement(totalSql)) {
                stmt.setString(1, symbol); stmt.setString(2, regime);
                var rs = stmt.executeQuery();
                if (rs.next()) total = rs.getInt("count");
            }
            if (total < minSamples || total == 0) return null;

            int wins = 0;
            try (var stmt = connection.prepareStatement(winSql)) {
                stmt.setString(1, symbol); stmt.setString(2, regime);
                var rs = stmt.executeQuery();
                if (rs.next()) wins = rs.getInt("count");
            }
            double avgWin = 0.0;
            try (var stmt = connection.prepareStatement(avgWinSql)) {
                stmt.setString(1, symbol); stmt.setString(2, regime);
                var rs = stmt.executeQuery();
                if (rs.next()) avgWin = rs.getDouble(1);
            }
            double avgLoss = 0.0;
            try (var stmt = connection.prepareStatement(avgLossSql)) {
                stmt.setString(1, symbol); stmt.setString(2, regime);
                var rs = stmt.executeQuery();
                if (rs.next()) avgLoss = rs.getDouble(1);
            }
            return new SymbolStatistics(total, (double) wins / total, avgWin, avgLoss);
        } catch (SQLException e) {
            logger.error("Failed to get regime-conditioned statistics for {} in {}", symbol, regime, e);
            return null;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /**
     * Rolling regime-conditioned statistics over the last {@code maxTrades} closed trades.
     * Used for Kelly fraction sizing: recent sample is more predictive than lifetime average.
     */
    public SymbolStatistics getRollingSymbolStatistics(String symbol, String regime, int maxTrades) {
        String sql = """
            SELECT pnl FROM active_trades
            WHERE symbol = ? AND regime = ? AND status = 'CLOSED'
            ORDER BY exit_time DESC
            LIMIT ?
            """;
        long stamp = lock.readLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            stmt.setString(2, regime);
            stmt.setInt(3, maxTrades);
            var rs = stmt.executeQuery();
            int total = 0, wins = 0;
            double sumWin = 0.0, sumLoss = 0.0;
            int winCount = 0, lossCount = 0;
            while (rs.next()) {
                double pnl = rs.getDouble(1);
                total++;
                if (pnl > 0) { wins++; sumWin += pnl; winCount++; }
                else if (pnl < 0) { sumLoss += Math.abs(pnl); lossCount++; }
            }
            if (total == 0) return null;
            double avgWin  = winCount  > 0 ? sumWin  / winCount  : 0.0;
            double avgLoss = lossCount > 0 ? sumLoss / lossCount : 0.0;
            return new SymbolStatistics(total, (double) wins / total, avgWin, avgLoss);
        } catch (SQLException e) {
            logger.error("Failed to get rolling statistics for {} in {}", symbol, regime, e);
            return null;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /**
     * Persist the current regime and increment its consecutive-day counter.
     * Idempotent within a calendar day — multiple calls on the same ET date only
     * count as one day, so the counter tracks actual trading days not cycle counts.
     * Key layout in bot_state:
     *   "regime_persist:current"  → e.g. "WEAK_BEAR"
     *   "regime_persist:days"     → e.g. "3"
     *   "regime_persist:date"     → e.g. "2026-07-27"  (ET date of last increment)
     */
    public void updateRegimePersistence(String newRegime) {
        String today = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York")).toString();
        String lastDate = loadBotState("regime_persist:date");
        if (today.equals(lastDate)) {
            // Already updated today — nothing to do
            return;
        }

        String currentRegime = loadBotState("regime_persist:current");
        int days = 1;
        if (newRegime.equals(currentRegime)) {
            String daysStr = loadBotState("regime_persist:days");
            if (daysStr != null) {
                try { days = Integer.parseInt(daysStr) + 1; } catch (NumberFormatException ignored) {}
            }
        }
        saveBotState("regime_persist:current", newRegime);
        saveBotState("regime_persist:days", String.valueOf(days));
        saveBotState("regime_persist:date", today);
        logger.info("Regime persistence: {} for {} consecutive day(s)", newRegime, days);
    }

    /**
     * Returns how many consecutive trading days the given regime has been active.
     * Returns 0 if the current persisted regime does not match, or no data exists.
     */
    public int getRegimePersistenceDays(String regime) {
        String current = loadBotState("regime_persist:current");
        if (!regime.equals(current)) return 0;
        String daysStr = loadBotState("regime_persist:days");
        if (daysStr == null) return 0;
        try { return Integer.parseInt(daysStr); } catch (NumberFormatException e) { return 0; }
    }

    /**
     * Check if there was a buy order for this symbol today (PDT detection).
     */
    public boolean hasBuyToday(String symbol, java.time.LocalDate date) {
        String sql = """
            SELECT COUNT(*) as count FROM active_trades 
            WHERE symbol = ? 
            AND DATE(entry_time) = ? 
            AND status IN ('OPEN', 'CLOSED')
            """;
        
        long stamp = lock.readLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setString(1, symbol);
            stmt.setString(2, date.toString());
            var rs = stmt.executeQuery();
            if (rs.next()) {
                return rs.getInt("count") > 0;
            }
        } catch (SQLException e) {
            logger.error("Failed to check buy today for {}", symbol, e);
        } finally {
            lock.unlockRead(stamp);
        }
        return false;
    }
    
    /**
     * Count day trades in the last N business days.
     */
    public int getDayTradesInLastNBusinessDays(int businessDays) {
        int calendarDays = (int)(businessDays * 1.5);
        
        String sql = """
            SELECT COUNT(*) as count FROM active_trades 
            WHERE status = 'CLOSED'
            AND DATE(entry_time) = DATE(exit_time)
            AND entry_time >= datetime('now', '-' || ? || ' days')
            """;
        
        long stamp = lock.readLock();
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setInt(1, calendarDays);
            var rs = stmt.executeQuery();
            if (rs.next()) {
                return rs.getInt("count");
            }
        } catch (SQLException e) {
            logger.error("Failed to count day trades", e);
        } finally {
            lock.unlockRead(stamp);
        }
        return 0;
    }
    
    // Helper methods for optimistic reads
    private double queryDouble(String sql, String columnName) {
        try (var stmt = connection.createStatement();
             var rs = stmt.executeQuery(sql)) {
            if (rs.next()) {
                return rs.getDouble(columnName);
            }
        } catch (SQLException e) {
            logger.error("Query failed: {}", sql, e);
        }
        return 0.0;
    }
    
    private int queryInt(String sql, String columnName) {
        try (var stmt = connection.createStatement();
             var rs = stmt.executeQuery(sql)) {
            if (rs.next()) {
                return rs.getInt(columnName);
            }
        } catch (SQLException e) {
            logger.error("Query failed: {}", sql, e);
        }
        return 0;
    }
    
    /**
     * Get recent trades for execution archive.
     * @param limit Maximum number of trades to return
     * @return List of recent trades as maps
     */
    public java.util.List<java.util.Map<String, Object>> getRecentTrades(int limit) {
        long stamp = lock.tryOptimisticRead();
        java.util.List<java.util.Map<String, Object>> trades = new java.util.ArrayList<>();
        
        try {
            String sql = "SELECT symbol, strategy, profile, broker, entry_time, entry_price, quantity, " +
                        "exit_time, exit_price, pnl, stop_loss, take_profit, status, exit_reason, entry_reason " +
                        "FROM active_trades ORDER BY entry_time DESC LIMIT ?";

            try (PreparedStatement stmt = connection.prepareStatement(sql)) {
                stmt.setInt(1, limit);
                ResultSet rs = stmt.executeQuery();

                while (rs.next()) {
                    java.util.Map<String, Object> trade = new java.util.HashMap<>();
                    trade.put("symbol", rs.getString("symbol"));
                    trade.put("strategy", rs.getString("strategy"));
                    trade.put("profile", rs.getString("profile"));
                    trade.put("broker", rs.getString("broker"));
                    trade.put("entryTime", rs.getString("entry_time"));
                    trade.put("entryPrice", rs.getDouble("entry_price"));
                    trade.put("quantity", rs.getDouble("quantity"));
                    trade.put("exitTime", rs.getString("exit_time"));
                    trade.put("exitPrice", rs.getDouble("exit_price"));
                    trade.put("status", rs.getString("status"));
                    // Only include pnl for closed trades (avoids 0.0 masquerading as closed)
                    double pnlVal = rs.getDouble("pnl");
                    if (!rs.wasNull()) trade.put("pnl", pnlVal);
                    trade.put("stopLoss", rs.getDouble("stop_loss"));
                    trade.put("takeProfit", rs.getDouble("take_profit"));
                    trade.put("exitReason", rs.getString("exit_reason"));
                    trade.put("entryReason", rs.getString("entry_reason"));
                    trades.add(trade);
                }
            }

            if (!lock.validate(stamp)) {
                stamp = lock.readLock();
                try {
                    // Re-read if validation failed
                    return getRecentTrades(limit);
                } finally {
                    lock.unlockRead(stamp);
                }
            }
        } catch (SQLException e) {
            logger.error("Failed to get recent trades", e);
        }
        
        return trades;
    }
    
    /**
     * Close any OPEN trade records for symbols no longer held on the broker.
     * Called during portfolio reconciliation to prevent ghost "OPEN" records accumulating
     * when a sell order fills between the reconcile recovery-insert and the next cycle.
     * Marks orphaned records as CANCELLED (null exit price/pnl) so they appear in history
     * but don't count toward P&L stats.
     * Only closes records older than minAgeMs to avoid race with just-inserted records.
     */
    public int closeOrphanedOpenTrades(String broker, java.util.Set<String> liveSymbols, long minAgeMs) {
        if (liveSymbols == null) liveSymbols = java.util.Collections.emptySet();
        // Build NOT IN clause — safe because symbols are validated ticker strings
        String placeholders = liveSymbols.isEmpty() ? "'__none__'" :
            liveSymbols.stream().map(s -> "?").collect(java.util.stream.Collectors.joining(","));
        String sql = "UPDATE trades SET status = 'CANCELLED', exit_time = ? " +
            "WHERE status = 'OPEN' AND broker = ? AND symbol NOT IN (" + placeholders + ") " +
            "AND created_at <= datetime('now', '-' || ? || ' seconds')";

        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement(sql)) {
            int idx = 1;
            stmt.setString(idx++, java.time.Instant.now().toString());
            stmt.setString(idx++, broker);
            for (String sym : liveSymbols) stmt.setString(idx++, sym);
            stmt.setLong(idx, minAgeMs / 1000);
            int updated = stmt.executeUpdate();
            if (updated > 0) {
                logger.warn("Closed {} orphaned OPEN trade record(s) for symbols no longer on broker", updated);
            }
            return updated;
        } catch (SQLException e) {
            logger.error("Failed to close orphaned trades", e);
            return 0;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Close database connection.
     * Should be called on application shutdown.
     */
    public void close() {
        long stamp = lock.writeLock();
        try {
            if (connection != null && !connection.isClosed()) {
                connection.close();
                if (riskReservation != null) riskReservation.close();
                logger.info("Database connection closed");
            }
        } catch (SQLException e) {
            logger.error("Error closing database", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Export all trades as a list of maps suitable for JSON serialization.
     * @param status Filter by status ("OPEN", "CLOSED") or null for all
     * @return List of trade records
     */
    public java.util.List<java.util.Map<String, Object>> exportTrades(String status) {
        var trades = new java.util.ArrayList<java.util.Map<String, Object>>();
        String sql = status != null
            ? "SELECT * FROM active_trades WHERE status = ? ORDER BY entry_time DESC"
            : "SELECT * FROM active_trades ORDER BY entry_time DESC";

        long stamp = lock.readLock();
        try (var stmt = status != null
                ? connection.prepareStatement(sql)
                : connection.prepareStatement(sql)) {
            if (status != null) {
                ((PreparedStatement) stmt).setString(1, status);
            }
            var rs = stmt.executeQuery();
            while (rs.next()) {
                var trade = new java.util.LinkedHashMap<String, Object>();
                trade.put("id", rs.getInt("id"));
                trade.put("symbol", rs.getString("symbol"));
                trade.put("strategy", rs.getString("strategy"));
                trade.put("profile", rs.getString("profile"));
                trade.put("broker", rs.getString("broker"));
                trade.put("entryTime", rs.getString("entry_time"));
                trade.put("exitTime", rs.getString("exit_time"));
                trade.put("entryPrice", rs.getDouble("entry_price"));
                trade.put("exitPrice", rs.getDouble("exit_price"));
                trade.put("quantity", rs.getDouble("quantity"));
                trade.put("pnl", rs.getDouble("pnl"));
                trade.put("status", rs.getString("status"));
                trade.put("stopLoss", rs.getDouble("stop_loss"));
                trade.put("takeProfit", rs.getDouble("take_profit"));
                trade.put("createdAt", rs.getString("created_at"));
                // Stored on every closeTrade()/setEntryReason() call since the exit_reason/
                // entry_reason migration, but never surfaced via this export until 2026-09-03 —
                // the data existed, SELECT * already returned it, it just wasn't mapped out.
                trade.put("exitReason", rs.getString("exit_reason"));
                trade.put("entryReason", rs.getString("entry_reason"));
                trades.add(trade);
            }
        } catch (SQLException e) {
            logger.error("Failed to export trades", e);
        } finally {
            lock.unlockRead(stamp);
        }
        return trades;
    }

    /**
     * Export all trades as CSV string.
     * @param status Filter by status ("OPEN", "CLOSED") or null for all
     * @return CSV string with header row
     */
    public String exportTradesAsCsv(String status) {
        var sb = new StringBuilder();
        sb.append("id,symbol,strategy,profile,broker,entry_time,exit_time,entry_price,exit_price,quantity,pnl,status,stop_loss,take_profit,created_at,exit_reason,entry_reason\n");

        var trades = exportTrades(status);
        for (var trade : trades) {
            sb.append(trade.get("id")).append(',');
            sb.append(csvEscape(trade.get("symbol"))).append(',');
            sb.append(csvEscape(trade.get("strategy"))).append(',');
            sb.append(csvEscape(trade.get("profile"))).append(',');
            sb.append(csvEscape(trade.get("broker"))).append(',');
            sb.append(csvEscape(trade.get("entryTime"))).append(',');
            sb.append(csvEscape(trade.get("exitTime"))).append(',');
            sb.append(trade.get("entryPrice")).append(',');
            sb.append(trade.get("exitPrice")).append(',');
            sb.append(trade.get("quantity")).append(',');
            sb.append(trade.get("pnl")).append(',');
            sb.append(csvEscape(trade.get("status"))).append(',');
            sb.append(trade.get("stopLoss")).append(',');
            sb.append(trade.get("takeProfit")).append(',');
            sb.append(csvEscape(trade.get("createdAt"))).append(',');
            sb.append(csvEscape(trade.get("exitReason"))).append(',');
            sb.append(csvEscape(trade.get("entryReason"))).append('\n');
        }
        return sb.toString();
    }

    private static String csvEscape(Object value) {
        if (value == null) return "";
        String str = value.toString();
        if (str.contains(",") || str.contains("\"") || str.contains("\n")) {
            return "\"" + str.replace("\"", "\"\"") + "\"";
        }
        return str;
    }

    // P0: persisted, fail-closed order intents. Never treat a failed DB write as
    // permission to submit a broker order. One active intent per broker+symbol.
    public record BrokerEntryIntent(String broker, String symbol, String clientOrderId,
                                    String state, double intendedQty, double stopLoss, double takeProfit,
                                    String etfBand) {
        public BrokerEntryIntent(String broker, String symbol, String clientOrderId,
                                 String state, double intendedQty, double stopLoss, double takeProfit) {
            this(broker, symbol, clientOrderId, state, intendedQty, stopLoss, takeProfit, null);
        }
    }

    public boolean claimBrokerEntryIntent(String broker, String symbol, String clientOrderId) {
        return claimBrokerEntryIntent(broker, symbol, clientOrderId, 0, 0, 0);
    }

    public boolean claimBrokerEntryIntent(String broker, String symbol, String clientOrderId,
                                          double quantity, double stopLoss, double takeProfit) {
        return claimBrokerEntryIntent(broker, symbol, clientOrderId, quantity, stopLoss, takeProfit, null);
    }

    public boolean claimBrokerEntryIntent(String broker, String symbol, String clientOrderId,
            double quantity, double stopLoss, double takeProfit, String etfBand) {
        return insertEntryIntent(broker, symbol, clientOrderId, quantity, stopLoss, takeProfit, etfBand, null);
    }

    /** Serialize a durable BUY admission against another profile committing a session trip. */
    public boolean claimEntryIntentUnlessTripped(String broker, String accountId, java.time.LocalDate date,
            String symbol, String clientOrderId, double quantity, double stopLoss, double takeProfit) {
        return claimEntryIntentUnlessTripped(broker, accountId, date, symbol, clientOrderId,
                quantity, stopLoss, takeProfit, null);
    }

    public boolean claimEntryIntentUnlessTripped(String broker, String accountId, java.time.LocalDate date,
            String symbol, String clientOrderId, double quantity, double stopLoss, double takeProfit,
            String etfBand) {
        var session = new SessionTripStore.Session(broker.toLowerCase(java.util.Locale.ROOT), accountId, date);
        return insertEntryIntent(broker, symbol, clientOrderId, quantity, stopLoss, takeProfit, etfBand, session);
    }

    private boolean insertEntryIntent(String broker, String symbol, String clientOrderId, double quantity,
            double stopLoss, double takeProfit, String etfBand, SessionTripStore.Session session) {
        if (etfBand != null && !java.util.Set.of("QUIET", "NORMAL", "FAST").contains(etfBand))
            throw new IllegalArgumentException("Unknown ETF intent band");
        // Recheck the one-position-per-symbol admission at the durable claim, not just
        // from an earlier broker/DB snapshot. Alias and unknown-owner rows only veto;
        // never normalize an identity into authorization or release a journal here.
        String insert = """
            INSERT OR IGNORE INTO broker_entry_intents(
                broker, symbol, client_order_id, state, intended_qty, intended_stop, intended_take_profit,
                intended_etf_band)
            SELECT ?, ?, ?, 'SUBMITTING', ?, ?, ?, ?
            WHERE NOT EXISTS (SELECT 1 FROM urgent_exit_incidents
                              WHERE trim(broker, ' ' || char(9,10,11,12,13)) = ? COLLATE NOCASE)
              AND NOT EXISTS (SELECT 1 FROM (SELECT ? AS broker, ? AS symbol) requested
                  WHERE requested.broker IS NULL OR requested.symbol IS NULL
                     OR requested.broker='' OR requested.symbol=''
                     OR trim(requested.broker, ' ' || char(9,10,11,12,13)) IS NOT requested.broker COLLATE BINARY
                     OR trim(requested.symbol, ' ' || char(9,10,11,12,13)) IS NOT requested.symbol COLLATE BINARY
                     OR EXISTS (SELECT 1 FROM broker_entry_intents e
                          WHERE trim(e.symbol, ' ' || char(9,10,11,12,13))=requested.symbol COLLATE NOCASE
                            AND (trim(e.broker, ' ' || char(9,10,11,12,13))=requested.broker COLLATE NOCASE
                                 OR e.broker IS NULL OR trim(e.broker, ' ' || char(9,10,11,12,13))=''))
                     OR EXISTS (SELECT 1 FROM broker_exit_intents x
                          WHERE trim(x.symbol, ' ' || char(9,10,11,12,13))=requested.symbol COLLATE NOCASE
                            AND (trim(x.broker, ' ' || char(9,10,11,12,13))=requested.broker COLLATE NOCASE
                                 OR x.broker IS NULL OR trim(x.broker, ' ' || char(9,10,11,12,13))=''))
                     OR EXISTS (SELECT 1 FROM trades t
                          WHERE (t.status IS NULL OR t.status NOT IN ('CLOSED','CANCELLED'))
                            AND trim(t.symbol, ' ' || char(9,10,11,12,13))=requested.symbol COLLATE NOCASE
                            AND (trim(t.broker, ' ' || char(9,10,11,12,13))=requested.broker COLLATE NOCASE
                                 OR t.broker IS NULL OR trim(t.broker, ' ' || char(9,10,11,12,13))='')))
            """;
        if (session != null) insert += """
            AND NOT EXISTS (SELECT 1 FROM session_risk_trips
                              WHERE broker = ? AND account_id = ? AND trading_date = ?)
            """;
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement(insert)) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            ps.setString(3, clientOrderId);
            ps.setDouble(4, quantity);
            ps.setDouble(5, stopLoss);
            ps.setDouble(6, takeProfit);
            ps.setString(7, etfBand);
            ps.setString(8, broker);
            ps.setString(9, broker);
            ps.setString(10, symbol);
            if (session != null) {
                ps.setString(11, session.broker());
                ps.setString(12, session.accountId());
                ps.setString(13, session.tradingDate().toString());
            }
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot persist broker entry intent; no order may be sent", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public BrokerEntryIntent getBrokerEntryIntent(String broker, String symbol) {
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement("""
            SELECT client_order_id, state, intended_qty, intended_stop, intended_take_profit,
                   intended_etf_band FROM broker_entry_intents
            WHERE broker = ? AND symbol = ?
            """)) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? new BrokerEntryIntent(
                    broker, symbol, rs.getString(1), rs.getString(2),
                    rs.getDouble(3), rs.getDouble(4), rs.getDouble(5), rs.getString(6)) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot verify broker entry intent", e);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    public record RecoveredEntryFill(String orderId, double quantity, double price, Instant observedAt,
                                     boolean terminal) {}

    /**
     * Materialize a verified cumulative BUY observation in the same guarded write
     * as its original client ID and ETF band. A partial lot is provisional: only
     * the very same broker order may advance it, and only before any exit activity.
     * Repeating the same observation must not insert another trade or move timestamps.
     */
    public boolean reconcileRecoveredEntry(BrokerEntryIntent intent, ReconciliationLot previous,
            String profile, RecoveredEntryFill fill) {
        if (intent == null || fill == null || fill.observedAt() == null
                || fill.orderId() == null || fill.orderId().isBlank()
                || intent.clientOrderId() == null || intent.clientOrderId().isBlank()
                || !Double.isFinite(intent.intendedQty()) || !Double.isFinite(fill.quantity())
                || !Double.isFinite(fill.price()) || fill.price()<=0 || fill.quantity()<=0
                || fill.quantity()>intent.intendedQty() || (!fill.terminal() && fill.quantity()>=intent.intendedQty())
                || !Double.isFinite(intent.stopLoss()) || intent.stopLoss()<=0
                || !Double.isFinite(intent.takeProfit()) || intent.takeProfit()<=fill.price()) return false;
        if (previous != null && (!previous.entryFillPending()
                || !intent.symbol().equals(previous.symbol())
                || !intent.clientOrderId().equals(previous.entryClientId())
                || !fill.orderId().equals(previous.entryBrokerOrderId())
                || fill.quantity()<previous.quantity()
                || (fill.quantity()==previous.quantity() && fill.price()!=previous.price())
                || previous.exitClientId()!=null || previous.alreadySold()!=0
                || previous.observedTargetId()!=null || previous.observedTargetQty()!=0
                || previous.observedTargetPrice()!=0)) return false;
        long stamp = lock.writeLock();
        try {
            if (!connection.getAutoCommit())
                throw new SQLException("Unexpected transaction in recovered BUY persistence");
            try {
                connection.setAutoCommit(false);
            } catch (SQLException failure) {
                // A driver failure changing transaction mode cannot be treated as
                // a guaranteed clean connection for subsequent writes.
                closeUnknownTransaction(failure);
                throw failure;
            }
            boolean transactionResolved = false;
            try {
                if (!writeRecoveredEntry(intent,previous,profile,fill)) {
                    connection.rollback();
                    transactionResolved = true;
                    return false;
                }
                // The observed broker order confirms acknowledgement. Commit this
                // transition in the SAME SQLite transaction as the exact lot write:
                // a power/process failure cannot leave a terminal recovered lot
                // with its original intent still SUBMITTING.
                try (var ack=connection.prepareStatement("""
                        UPDATE broker_entry_intents SET state='ACKNOWLEDGED',updated_at=datetime('now')
                        WHERE broker=? AND symbol=? AND client_order_id=?
                          AND intended_qty=? AND intended_stop=? AND intended_take_profit=?
                          AND intended_etf_band IS ? AND state IN ('SUBMITTING','ACKNOWLEDGED')
                        """)) {
                    bindRecoveredIntent(ack,1,intent);
                    if (ack.executeUpdate()!=1)
                        throw new SQLException("Exact recovered BUY intent could not be acknowledged");
                }
                connection.commit();
                transactionResolved = true;
                return true;
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                    transactionResolved = true;
                } catch (SQLException rollbackFailure) {
                    // Never reenable autocommit after an unknown rollback (that
                    // could commit the failed partial transaction), even if close fails.
                    failure.addSuppressed(rollbackFailure);
                    closeUnknownTransaction(failure);
                }
                throw failure;
            } finally {
                if (transactionResolved) {
                    try { connection.setAutoCommit(true); }
                    catch (SQLException modeFailure) {
                        closeUnknownTransaction(modeFailure);
                        throw modeFailure;
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot reconcile verified BUY observation",e);
        } finally { lock.unlockWrite(stamp); }
    }

    private void closeUnknownTransaction(Throwable failure) {
        try { connection.close(); }
        catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
    }

    // Caller holds the write lock and owns the SQLite transaction.
    private boolean writeRecoveredEntry(BrokerEntryIntent intent, ReconciliationLot previous,
            String profile, RecoveredEntryFill fill) throws SQLException {
        // Recheck every identity and original risk setting inside the write.
        String currentIntent = """
            EXISTS (SELECT 1 FROM broker_entry_intents e WHERE e.broker=? AND e.symbol=?
                AND e.client_order_id=? AND e.state IN ('SUBMITTING','ACKNOWLEDGED')
                AND e.intended_qty=? AND e.intended_stop=? AND e.intended_take_profit=?
                AND e.intended_etf_band IS ?)
            """;
        if (previous == null) {
            String sql = """
                INSERT INTO trades(symbol,strategy,profile,broker,entry_time,entry_price,quantity,status,
                   stop_loss,take_profit,entry_client_order_id,entry_broker_order_id,entry_etf_band,entry_fill_pending)
                SELECT ?, 'recovered', ?, ?, ?, ?, ?, 'OPEN', ?, ?, ?, ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM trades t
                   WHERE t.entry_client_order_id=? OR ((t.status IS NULL OR t.status NOT IN ('CLOSED','CANCELLED'))
                       AND trim(t.symbol)=? COLLATE NOCASE
                       AND (trim(t.broker)=? COLLATE NOCASE OR t.broker IS NULL OR trim(t.broker)='')))
                AND NOT EXISTS (SELECT 1 FROM broker_exit_intents x WHERE trim(x.broker)=? COLLATE NOCASE
                    AND trim(x.symbol)=? COLLATE NOCASE)
                """ + " AND " + currentIntent;
            try (var q=connection.prepareStatement(sql)) {
                q.setString(1,intent.symbol()); q.setString(2,profile); q.setString(3,intent.broker());
                q.setString(4,fill.observedAt().toString()); q.setDouble(5,fill.price());
                q.setDouble(6,fill.quantity()); q.setDouble(7,intent.stopLoss());
                q.setDouble(8,intent.takeProfit()); q.setString(9,intent.clientOrderId());
                q.setString(10,fill.orderId()); q.setString(11,intent.etfBand());
                q.setBoolean(12,!fill.terminal()); q.setString(13,intent.clientOrderId());
                q.setString(14,intent.symbol()); q.setString(15,intent.broker());
                q.setString(16,intent.broker()); q.setString(17,intent.symbol());
                bindRecoveredIntent(q,18,intent);
                return q.executeUpdate()==1;
            }
        }
        // No growth or terminal transition: recheck the exact row but leave
        // its original timestamp and all risk levels untouched.
        String sql = """
            UPDATE trades SET quantity=?,entry_price=?,
                   entry_time=CASE WHEN quantity=? AND ?=1 THEN entry_time ELSE ? END,
                   entry_fill_pending=?
            WHERE id=? AND broker=? AND symbol=? AND status='OPEN'
              AND entry_client_order_id=? AND entry_broker_order_id=? AND entry_etf_band IS ?
              AND entry_fill_pending=1 AND quantity=? AND entry_price=? AND entry_time=?
              AND take_profit>? AND COALESCE(partial_qty_sold,0)=0
              AND COALESCE(partial_exits_executed,0)=0 AND observed_take_profit_id IS NULL
              AND COALESCE(observed_take_profit_qty,0)=0 AND COALESCE(observed_take_profit_avg_price,0)=0
              AND NOT EXISTS (SELECT 1 FROM trades other WHERE other.id<>trades.id
                  AND (other.entry_client_order_id=trades.entry_client_order_id
                       OR ((other.status IS NULL OR other.status NOT IN ('CLOSED','CANCELLED'))
                           AND trim(other.symbol)=trades.symbol COLLATE NOCASE
                           AND (trim(other.broker)=trades.broker COLLATE NOCASE
                                OR other.broker IS NULL OR trim(other.broker)=''))))
              AND NOT EXISTS (SELECT 1 FROM protected_exit_amendments a WHERE a.lot_id=trades.id)
              AND NOT EXISTS (SELECT 1 FROM broker_exit_intents x
                  WHERE x.trade_id=trades.id OR (trim(x.symbol)=trades.symbol COLLATE NOCASE
                      AND trim(x.broker)=trades.broker COLLATE NOCASE))
              """ + " AND " + currentIntent;
        try (var q=connection.prepareStatement(sql)) {
            q.setDouble(1,fill.quantity()); q.setDouble(2,fill.price()); q.setDouble(3,fill.quantity());
            q.setBoolean(4,!fill.terminal());
            q.setString(5,fill.observedAt().isBefore(previous.entryTime())
                    ? previous.entryTime().toString() : fill.observedAt().toString());
            q.setBoolean(6,!fill.terminal()); q.setLong(7,previous.id());
            q.setString(8,intent.broker()); q.setString(9,intent.symbol()); q.setString(10,intent.clientOrderId());
            q.setString(11,fill.orderId()); q.setString(12,intent.etfBand()); q.setDouble(13,previous.quantity());
            q.setDouble(14,previous.price()); q.setString(15,previous.entryTime().toString());
            q.setDouble(16,fill.price()); bindRecoveredIntent(q,17,intent);
            return q.executeUpdate()==1;
        }
    }

    private static void bindRecoveredIntent(java.sql.PreparedStatement q,int i,BrokerEntryIntent intent)
            throws SQLException {
        q.setString(i++,intent.broker()); q.setString(i++,intent.symbol());
        q.setString(i++,intent.clientOrderId()); q.setDouble(i++,intent.intendedQty());
        q.setDouble(i++,intent.stopLoss()); q.setDouble(i++,intent.takeProfit());
        q.setString(i,intent.etfBand());
    }

    public void updateBrokerEntryIntent(String broker, String symbol, String clientOrderId, String state) {
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement("""
            UPDATE broker_entry_intents SET state = ?, updated_at = datetime('now')
            WHERE broker = ? AND symbol = ? AND client_order_id = ?
            """)) {
            ps.setString(1, state);
            ps.setString(2, broker);
            ps.setString(3, symbol);
            ps.setString(4, clientOrderId);
            if (ps.executeUpdate() != 1) throw new IllegalStateException("Broker entry intent missing");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot persist broker entry state", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Only release a claimed entry after confirmed no-fill terminal state and
     * independent broker positions/open-orders checks. Never delete after a timeout.
     */
    public void releaseBrokerEntryIntent(String broker, String symbol, String clientOrderId) {
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement("""
            DELETE FROM broker_entry_intents
            WHERE broker = ? AND symbol = ? AND client_order_id = ?
            """)) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            ps.setString(3, clientOrderId);
            if (ps.executeUpdate() != 1) throw new IllegalStateException("Broker entry intent missing");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot release broker entry intent", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Release only the exact settled terminal partial and (if sampled) its urgent
     * generation. The caller has freshly verified both broker order identities,
     * terminal quantities/prices and flat inventory. The consumed SELL is retained.
     * Every local predicate is checked in one SQLite transaction, not an earlier
     * open-lot snapshot. No position close or broker mutation is authorized here.
     */
    public boolean resolveTerminalPartialSettlement(BrokerEntryIntent entry, UrgentExitIncident incident,
            String parentId, BrokerExitIntent sell, double buyPrice, double sellPrice, Instant soldAt,
            long evidenceDeadlineNanos) {
        if (entry == null || sell == null || soldAt == null || !"ACKNOWLEDGED".equals(entry.state())
                || !"alpaca".equals(entry.broker()) || !"CONSUMED".equals(sell.state())
                || parentId == null || parentId.isBlank() || !parentId.equals(parentId.strip())
                || entry.clientOrderId() == null || sell.clientOrderId() == null
                || entry.clientOrderId().equals(sell.clientOrderId())
                || !Double.isFinite(sell.quantity()) || sell.quantity() <= 0
                || !Double.isFinite(entry.intendedQty()) || sell.quantity() >= entry.intendedQty()
                || !Double.isFinite(buyPrice) || buyPrice <= 0 || !Double.isFinite(sellPrice) || sellPrice <= 0
                || (incident != null && (!entry.broker().equals(incident.broker())
                    || !entry.symbol().equals(incident.symbol()) || incident.generation() == null
                    || incident.generation().isBlank()))) return false;
        long stamp = lock.writeLock();
        try {
            if (System.nanoTime() - evidenceDeadlineNanos >= 0 || !connection.getAutoCommit()) return false;
            connection.setAutoCommit(false);
            boolean transactionResolved = false;
            try {
                // Refuse aliases, duplicate IDs, historical ambiguity, unfinalized fills,
                // unmatched local exits, unlinked SELLs and any outstanding amendment.
                String sql = """
                    SELECT t.entry_time FROM broker_entry_intents e
                    JOIN trades t ON t.broker=e.broker AND t.symbol=e.symbol AND t.entry_client_order_id=e.client_order_id
                    JOIN broker_exit_intents x ON x.trade_id=t.id AND x.broker=t.broker AND x.symbol=t.symbol
                    WHERE e.broker=? AND e.symbol=? AND e.client_order_id=? AND e.state='ACKNOWLEDGED'
                      AND e.intended_qty=? AND e.intended_stop=? AND e.intended_take_profit=? AND e.intended_etf_band IS ?
                      AND t.strategy='recovered' AND t.status='CLOSED' AND t.entry_fill_pending=0
                      AND t.entry_broker_order_id=? AND t.entry_etf_band IS e.intended_etf_band
                      AND t.quantity=? AND t.entry_price=? AND t.exit_price=? AND t.exit_time=?
                      AND t.partial_qty_sold IS 0.0 AND t.observed_take_profit_id IS NULL
                      AND t.observed_take_profit_qty IS 0.0 AND COALESCE(t.observed_take_profit_avg_price,0)=0
                      AND x.client_order_id=? AND x.quantity=t.quantity AND x.state='CONSUMED'
                      AND (SELECT count(*) FROM trades dup WHERE dup.entry_client_order_id=t.entry_client_order_id
                            OR dup.entry_broker_order_id=t.entry_broker_order_id)=1
                      AND NOT EXISTS (SELECT 1 FROM trades other WHERE other.id<>t.id
                            AND trim(other.symbol)=t.symbol COLLATE NOCASE
                            AND (trim(other.broker)=t.broker COLLATE NOCASE OR other.broker IS NULL OR trim(other.broker)='')
                            AND other.status IS NOT 'CLOSED')
                      AND (SELECT count(*) FROM broker_entry_intents variant
                            WHERE variant.client_order_id=e.client_order_id OR
                                 (trim(variant.symbol)=e.symbol COLLATE NOCASE
                                  AND (trim(variant.broker)=e.broker COLLATE NOCASE OR variant.broker IS NULL OR trim(variant.broker)='')))=1
                      AND (SELECT count(*) FROM broker_exit_intents variant
                            WHERE variant.trade_id=t.id OR variant.client_order_id=x.client_order_id OR
                                 (trim(variant.symbol)=t.symbol COLLATE NOCASE
                                  AND (trim(variant.broker)=t.broker COLLATE NOCASE OR variant.broker IS NULL OR trim(variant.broker)='')))=1
                      AND NOT EXISTS (SELECT 1 FROM protected_exit_amendments a WHERE a.lot_id=t.id)
                      AND (SELECT count(*) FROM urgent_exit_incidents i
                            WHERE trim(i.symbol)=t.symbol COLLATE NOCASE
                              AND (trim(i.broker)=t.broker COLLATE NOCASE OR i.broker IS NULL OR trim(i.broker)=''))=?
                      AND (? IS NULL OR EXISTS (SELECT 1 FROM urgent_exit_incidents i
                            WHERE i.broker=t.broker AND i.symbol=t.symbol AND i.generation=?
                             AND COALESCE(julianday(i.first_failed_ms/1000.0,'unixepoch')>=julianday(t.entry_time),0)
                             AND COALESCE(julianday(i.first_failed_ms/1000.0,'unixepoch')<=julianday(t.exit_time),0)))
                    """;
                boolean proved;
                try (var q = connection.prepareStatement(sql)) {
                    bindRecoveredIntent(q,1,entry);
                    q.setString(8,parentId); q.setDouble(9,sell.quantity()); q.setDouble(10,buyPrice);
                    q.setDouble(11,sellPrice); q.setString(12,soldAt.toString()); q.setString(13,sell.clientOrderId());
                    q.setInt(14,incident==null?0:1);
                    q.setString(15,incident==null?null:incident.generation());
                    q.setString(16,incident==null?null:incident.generation());
                    try (var row=q.executeQuery()) {
                        proved=row.next();
                        if (proved) {
                            try { proved=!Instant.parse(row.getString(1)).isAfter(soldAt) && !row.next(); }
                            catch (RuntimeException malformed) { proved=false; }
                        }
                    }
                }
                if (!proved || System.nanoTime() - evidenceDeadlineNanos >= 0) {
                    connection.rollback(); transactionResolved=true; return false;
                }
                try (var q=connection.prepareStatement("""
                    DELETE FROM broker_entry_intents WHERE broker=? AND symbol=? AND client_order_id=? AND state='ACKNOWLEDGED'
                    """)) {
                    q.setString(1,entry.broker()); q.setString(2,entry.symbol()); q.setString(3,entry.clientOrderId());
                    if (q.executeUpdate()!=1) { connection.rollback(); transactionResolved=true; return false; }
                }
                if (incident!=null) {
                    try (var q=connection.prepareStatement("""
                        DELETE FROM urgent_exit_incidents WHERE broker=? AND symbol=? AND generation=?
                        """)) {
                        q.setString(1,incident.broker()); q.setString(2,incident.symbol()); q.setString(3,incident.generation());
                        if (q.executeUpdate()!=1) { connection.rollback(); transactionResolved=true; return false; }
                    }
                }
                if (System.nanoTime() - evidenceDeadlineNanos >= 0) {
                    connection.rollback(); transactionResolved=true; return false;
                }
                connection.commit(); transactionResolved=true; return true;
            } catch (SQLException | RuntimeException | Error failure) {
                try { connection.rollback(); transactionResolved=true; }
                catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                    closeUnknownTransaction(failure);
                }
                throw failure;
            } finally {
                if (transactionResolved) {
                    try { connection.setAutoCommit(true); }
                    catch (SQLException modeFailure) { closeUnknownTransaction(modeFailure); throw modeFailure; }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot settle verified terminal partial",e);
        } finally { lock.unlockWrite(stamp); }
    }

    /** Durable unfilled SELL submission; never send twice after timeout. */
    /** Operator reconciliation evidence. These rows never authorize a new SELL after restart. */
    public void rememberUrgentExit(String broker, String symbol, long firstFailedMs, String reason) {
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement("""
                INSERT INTO urgent_exit_incidents(broker,symbol,first_failed_ms,reason,generation)
                VALUES(?,?,?,?,lower(hex(randomblob(16))))
                ON CONFLICT(broker,symbol) DO UPDATE SET generation=excluded.generation
                """)) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            ps.setLong(3, firstFailedMs);
            ps.setString(4, reason);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot journal urgent exit", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public record UrgentExitIncident(String broker, String symbol, String generation) {}

    public java.util.List<UrgentExitIncident> unresolvedUrgentExits(String broker) {
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement("SELECT broker,symbol,generation FROM urgent_exit_incidents WHERE broker=?")) {
            ps.setString(1, broker);
            var incidents = new java.util.ArrayList<UrgentExitIncident>();
            try (var rows = ps.executeQuery()) {
                while (rows.next()) incidents.add(new UrgentExitIncident(rows.getString(1), rows.getString(2), rows.getString(3)));
            }
            return incidents;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read urgent exit journal", e);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /** Case-folded presence is a negative gate only, never authority to resolve another incident. */
    public boolean hasUrgentExitIncidentForSymbol(String broker, String symbol) {
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement("""
                SELECT 1 FROM urgent_exit_incidents WHERE broker=? COLLATE NOCASE AND symbol=? COLLATE NOCASE
                """)) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            try (var rows = ps.executeQuery()) { return rows.next(); }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot verify urgent exit journal presence", e);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /**
     * A repeated journal write invalidates any older broker snapshot, including after delete/reinsert.
     * Broker flatness does not prove the corresponding local lot was reconciled. Check the
     * terminal local state atomically with the generation CAS; never close or archive a lot here.
     */
    public boolean resolveUrgentExit(UrgentExitIncident sampled) {
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement("""
                DELETE FROM urgent_exit_incidents WHERE broker=? AND symbol=? AND generation=?
                AND NOT EXISTS (
                    SELECT 1 FROM trades t
                    WHERE t.symbol=urgent_exit_incidents.symbol COLLATE NOCASE
                      AND (t.broker=urgent_exit_incidents.broker COLLATE NOCASE
                           OR t.broker IS NULL OR trim(t.broker)='')
                      AND NOT (t.status IS 'CLOSED' OR (
                          t.status IS 'CANCELLED'
                          AND substr(t.exit_time,-1,1) IS 'Z' AND substr(t.entry_time,-1,1) IS 'Z'
                          AND COALESCE(julianday(t.exit_time) >= julianday(t.entry_time), 0)
                          AND COALESCE(julianday(t.exit_time) < julianday(urgent_exit_incidents.first_failed_ms / 1000.0, 'unixepoch'), 0)
                          AND t.entry_client_order_id IS NULL AND t.exit_price IS NULL AND t.pnl IS NULL
                          AND t.partial_qty_sold IS 0.0 AND t.observed_take_profit_qty IS 0.0
                          AND t.observed_take_profit_id IS NULL
                          AND NOT EXISTS (SELECT 1 FROM protected_exit_amendments a WHERE a.lot_id=t.id)
                          AND NOT EXISTS (SELECT 1 FROM broker_exit_intents x WHERE x.trade_id=t.id)
                      ))
                )
                """)) {
            ps.setString(1, sampled.broker());
            ps.setString(2, sampled.symbol());
            ps.setString(3, sampled.generation());
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot resolve urgent exit journal", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public record ExitAmendment(long lotId, String parentId, String takeProfitId, String stopId,
                                String clientId, String replacementId, String targetPrice,
                                String rootTakeProfitId) {
        public ExitAmendment(long lotId, String parentId, String takeProfitId, String stopId,
                             String clientId, String replacementId, String targetPrice) {
            this(lotId, parentId, takeProfitId, stopId, clientId, replacementId, targetPrice, takeProfitId);
        }
        public ExitAmendment(long lotId, String parentId, String takeProfitId, String stopId,
                             String clientId, String replacementId) {
            this(lotId, parentId, takeProfitId, stopId, clientId, replacementId, null);
        }
    }

    public ExitAmendment getExitAmendment(long lotId) {
        long stamp = lock.readLock();
        try (var q = connection.prepareStatement("SELECT * FROM protected_exit_amendments WHERE lot_id=?")) {
            q.setLong(1, lotId);
            try (var r = q.executeQuery()) {
                return r.next() ? new ExitAmendment(lotId, r.getString("parent_id"), r.getString("take_profit_id"),
                    r.getString("stop_id"), r.getString("client_id"), r.getString("replacement_id"),
                    r.getString("target_price"), r.getString("root_take_profit_id") == null
                        ? r.getString("take_profit_id") : r.getString("root_take_profit_id")) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Exit amendment lookup unavailable", e);
        } finally { lock.unlockRead(stamp); }
    }

    public boolean hasPendingExitAmendment(String broker, String symbol) {
        long stamp = lock.readLock();
        try (var q = connection.prepareStatement("""
                SELECT 1 FROM protected_exit_amendments a JOIN trades t ON t.id=a.lot_id
                WHERE t.status='OPEN' AND t.broker=? COLLATE NOCASE AND t.symbol=? COLLATE NOCASE
                """)) {
            q.setString(1, broker);
            q.setString(2, symbol);
            try (var r = q.executeQuery()) { return r.next(); }
        } catch (SQLException e) {
            throw new IllegalStateException("Pending exit amendment lookup unavailable", e);
        } finally { lock.unlockRead(stamp); }
    }

    /** EOD verification: an acknowledgement alone is not a reconciled fill. */
    public boolean hasUnresolvedBrokerIntents(String broker) {
        long stamp = lock.readLock();
        try (var q = connection.prepareStatement("""
                SELECT EXISTS(SELECT 1 FROM trades t
                              WHERE (t.broker=? COLLATE NOCASE OR t.broker IS NULL OR trim(t.broker)='')
                                AND (t.status IS NULL OR t.status NOT IN ('CLOSED','CANCELLED')))
                    OR EXISTS(SELECT 1 FROM urgent_exit_incidents i WHERE i.broker=? COLLATE NOCASE)
                    OR EXISTS(SELECT 1 FROM protected_exit_amendments a LEFT JOIN trades t ON t.id=a.lot_id
                              WHERE t.id IS NULL OR ((t.broker=? COLLATE NOCASE OR t.broker IS NULL OR trim(t.broker)='')
                                                     AND t.status IS NOT 'CLOSED'))
                    OR EXISTS(SELECT 1 FROM broker_entry_intents e WHERE e.broker=? COLLATE NOCASE
                              AND (e.state IS NOT 'ACKNOWLEDGED' OR e.intended_qty IS NULL OR e.intended_qty<=0
                                OR (SELECT COUNT(*) FROM trades t
                                    WHERE t.entry_client_order_id=e.client_order_id)<>1
                                OR (SELECT COUNT(*) FROM trades t
                                    WHERE t.broker=e.broker AND t.symbol=e.symbol
                                      AND t.entry_client_order_id=e.client_order_id
                                      AND t.status='CLOSED' AND t.entry_fill_pending=0
                                      AND (t.quantity=e.intended_qty OR
                                           (t.entry_broker_order_id IS NOT NULL
                                            AND trim(t.entry_broker_order_id)<>''
                                            AND t.quantity>0 AND t.quantity<e.intended_qty)))<>1))
                    OR EXISTS(SELECT 1 FROM broker_exit_intents x WHERE x.broker=? COLLATE NOCASE
                              AND (x.state IS NOT 'CONSUMED'
                                OR NOT EXISTS(SELECT 1 FROM trades t
                                  WHERE t.id=x.trade_id AND t.broker=x.broker AND t.symbol=x.symbol
                                    AND t.status='CLOSED')))
                """)) {
            for (int i = 1; i <= 5; i++) q.setString(i, broker);
            try (var r = q.executeQuery()) {
                if (!r.next()) throw new IllegalStateException("No EOD intent verification result");
                return r.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot verify durable EOD obligations", e);
        } finally { lock.unlockRead(stamp); }
    }

    public boolean claimExitAmendment(ExitAmendment amendment, String broker, String symbol,
                                      String entryClientId, String targetPrice) {
        return claimExitAmendment(amendment, broker, symbol, entryClientId, targetPrice, false, null, null);
    }

    /** A software profit exit may not take ownership while an urgent incident exists. */
    public boolean claimProtectedExitForLot(ExitAmendment amendment, ReconciliationLot lot, String broker,
                                            boolean profitOnly) {
        if (lot == null || amendment == null || amendment.lotId() != lot.id()
                || lot.entryClientId() == null || lot.entryTime() == null || lot.exitClientId() != null || lot.alreadySold() != 0
                || lot.observedTargetId() != null || lot.observedTargetQty() != 0 || lot.observedTargetPrice() != 0
                || !Double.isFinite(lot.quantity()) || lot.quantity() <= 0) return false;
        return claimExitAmendment(amendment, broker, lot.symbol(), lot.entryClientId(),
                amendment.targetPrice(), profitOnly, lot.quantity(), lot.entryTime());
    }

    private boolean claimExitAmendment(ExitAmendment amendment, String broker, String symbol,
                                       String entryClientId, String targetPrice, boolean profitOnly, Double expectedQuantity, Instant expectedEntryTime) {
        if (amendment == null || !java.util.Objects.equals(amendment.rootTakeProfitId(), amendment.takeProfitId())
                || amendment.replacementId() != null) return false;
        long stamp = lock.writeLock();
        try (var q = connection.prepareStatement("""
                INSERT INTO protected_exit_amendments(lot_id,parent_id,take_profit_id,stop_id,client_id,target_price,root_take_profit_id)
                SELECT id,?,?,?,?,?,? FROM trades t WHERE id=? AND status='OPEN' AND broker=? AND symbol=?
                  AND entry_client_order_id=? AND partial_qty_sold IS 0.0
                  AND observed_take_profit_id IS NULL AND observed_take_profit_qty IS 0.0
                  AND COALESCE(observed_take_profit_avg_price,0)=0
                  AND (SELECT COUNT(*) FROM trades l WHERE l.broker=t.broker COLLATE NOCASE
                        AND l.symbol=t.symbol COLLATE NOCASE AND l.status='OPEN')=1
                  AND NOT EXISTS (SELECT 1 FROM broker_exit_intents x WHERE x.broker=t.broker COLLATE NOCASE
                        AND x.symbol=t.symbol COLLATE NOCASE)
                  AND (?=0 OR NOT EXISTS (SELECT 1 FROM urgent_exit_incidents u WHERE u.broker=t.broker COLLATE NOCASE
                        AND u.symbol=t.symbol COLLATE NOCASE))
                  AND (? IS NULL OR t.quantity=?)
                  AND (? IS NULL OR t.entry_time=?)
                ON CONFLICT(lot_id) DO NOTHING
                """)) {
            q.setString(1, amendment.parentId()); q.setString(2, amendment.takeProfitId());
            q.setString(3, amendment.stopId()); q.setString(4, amendment.clientId());
            q.setString(5, targetPrice); q.setString(6, amendment.rootTakeProfitId());
            q.setLong(7, amendment.lotId());
            q.setString(8, broker); q.setString(9, symbol); q.setString(10, entryClientId);
            q.setInt(11, profitOnly ? 1 : 0);
            q.setObject(12, expectedQuantity); q.setObject(13, expectedQuantity);
            String entryTime = expectedEntryTime == null ? null : expectedEntryTime.toString();
            q.setString(14, entryTime); q.setString(15, entryTime);
            return q.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot journal exit amendment", e);
        } finally { lock.unlockWrite(stamp); }
    }

    /** Replace an acknowledged earlier claim with a new urgent attempt atomically; ownership is never absent. */
    public boolean advanceExitAmendment(ExitAmendment previous, ExitAmendment next, ReconciliationLot lot,
                                         String broker, String symbol) {
        if (previous == null || next == null || previous.replacementId() == null || next.replacementId() != null
                || !previous.replacementId().equals(next.takeProfitId())) return false;
        return changeExitAmendment(previous, next, lot, broker, symbol);
    }

    /**
     * Advance a proven terminal rejected zero-fill amendment while its predecessor
     * is still the exact working limit. The caller must prove broker identity,
     * rejection and zero-fill; absence of a lookup is not proof. Ownership is
     * never removed, and the separate urgent incident must still exist.
     */
    public boolean advanceRejectedExitAmendment(ExitAmendment previous, ExitAmendment next,
                                                ReconciliationLot lot, String broker, String symbol) {
        if (previous == null || next == null || previous.replacementId() != null
                || next.replacementId() != null || !previous.takeProfitId().equals(next.takeProfitId())) return false;
        return changeExitAmendment(previous, next, lot, broker, symbol, true);
    }

    /** Only the typed local pre-submission deadline failure may restore the preceding claim. */
    public boolean restoreKnownUnsubmittedAmendment(ExitAmendment failed, ExitAmendment previous,
                                                      ReconciliationLot lot, String broker, String symbol) {
        if (failed == null || previous == null || failed.replacementId() != null) return false;
        String expectedPredecessor = previous.replacementId() != null ? previous.replacementId() : previous.takeProfitId();
        if (!expectedPredecessor.equals(failed.takeProfitId())) return false;
        return changeExitAmendment(failed, previous, lot, broker, symbol);
    }

    private boolean changeExitAmendment(ExitAmendment expected, ExitAmendment next, ReconciliationLot lot,
                                        String broker, String symbol) {
        return changeExitAmendment(expected, next, lot, broker, symbol, false);
    }

    private boolean changeExitAmendment(ExitAmendment expected, ExitAmendment next, ReconciliationLot lot,
                                        String broker, String symbol, boolean requireUrgentIncident) {
        if (lot == null || expected.lotId() != next.lotId() || expected.lotId() != lot.id()
                || !symbol.equals(lot.symbol()) || lot.entryClientId() == null || lot.entryTime() == null || lot.exitClientId() != null
                || !expected.parentId().equals(next.parentId()) || !expected.stopId().equals(next.stopId())
                || !expected.rootTakeProfitId().equals(next.rootTakeProfitId()) || expected.clientId().equals(next.clientId())
                || lot.alreadySold() != 0 || lot.observedTargetId() != null || lot.observedTargetQty() != 0 || lot.observedTargetPrice() != 0
                || !Double.isFinite(lot.quantity()) || lot.quantity() <= 0) return false;
        long stamp = lock.writeLock();
        try (var q = connection.prepareStatement("""
                UPDATE protected_exit_amendments SET take_profit_id=?,client_id=?,replacement_id=?,target_price=?,root_take_profit_id=?
                WHERE lot_id=? AND parent_id=? AND take_profit_id=? AND stop_id=?
                  AND client_id=? AND replacement_id IS ? AND target_price=?
                  AND COALESCE(root_take_profit_id,take_profit_id)=?
                  AND EXISTS (SELECT 1 FROM trades t WHERE t.id=protected_exit_amendments.lot_id
                    AND t.status='OPEN' AND t.broker=? AND t.symbol=?
                    AND t.entry_client_order_id=? AND t.quantity=? AND t.entry_time=?
                    AND t.partial_qty_sold IS 0.0 AND t.observed_take_profit_id IS NULL
                    AND t.observed_take_profit_qty IS 0.0 AND COALESCE(t.observed_take_profit_avg_price,0)=0)
                  AND (SELECT COUNT(*) FROM trades t WHERE t.broker=? COLLATE NOCASE AND t.symbol=? COLLATE NOCASE AND t.status='OPEN')=1
                  AND NOT EXISTS (SELECT 1 FROM broker_exit_intents x WHERE x.broker=? COLLATE NOCASE AND x.symbol=? COLLATE NOCASE)
                  AND (?=0 OR EXISTS(SELECT 1 FROM urgent_exit_incidents u WHERE u.broker=? AND u.symbol=?))
                """)) {
            q.setString(1, next.takeProfitId()); q.setString(2, next.clientId());
            q.setString(3, next.replacementId()); q.setString(4, next.targetPrice());
            q.setString(5, next.rootTakeProfitId()); q.setLong(6, expected.lotId());
            q.setString(7, expected.parentId()); q.setString(8, expected.takeProfitId());
            q.setString(9, expected.stopId()); q.setString(10, expected.clientId());
            q.setString(11, expected.replacementId()); q.setString(12, expected.targetPrice());
            q.setString(13, expected.rootTakeProfitId());
            q.setString(14, broker); q.setString(15, symbol); q.setString(16, lot.entryClientId());
            q.setDouble(17, lot.quantity()); q.setString(18, lot.entryTime().toString());
            q.setString(19, broker); q.setString(20, symbol);
            q.setString(21, broker); q.setString(22, symbol);
            q.setInt(23, requireUrgentIncident ? 1 : 0); q.setString(24, broker); q.setString(25, symbol);
            return q.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot advance exit amendment journal", e);
        } finally { lock.unlockWrite(stamp); }
    }

    public void acknowledgeExitAmendment(long lotId, String clientId, String replacementId) {
        long stamp = lock.writeLock();
        try (var q = connection.prepareStatement("""
                UPDATE protected_exit_amendments SET replacement_id=?
                WHERE lot_id=? AND client_id=? AND replacement_id IS NULL
                """)) {
            q.setString(1, replacementId); q.setLong(2, lotId); q.setString(3, clientId);
            if (q.executeUpdate() != 1) throw new IllegalStateException("Amendment ownership changed");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot persist exit amendment acknowledgement", e);
        } finally { lock.unlockWrite(stamp); }
    }

    /**
     * Compare and remove only the amendment/lot just reconciled by the caller against
     * authoritative terminal zero-fill broker evidence. Never use this for a pending
     * or partial execution, and never remove the separate urgent-exit incident here.
     */
    public boolean releaseTerminalNoFillAmendment(ExitAmendment amendment, ReconciliationLot lot,
                                                  String broker, String symbol) {
        return compareAndReleaseExitAmendment(amendment, lot, broker, symbol);
    }

    /**
     * Only the originating process may use this path, immediately after its
     * adapter proves a pre-delegate deadline abort. A timeout, absent order
     * lookup or lost acknowledgement is NOT such proof. Match the unacknowledged
     * claim exactly and keep the urgent-exit incident intact.
     */
    public boolean releaseKnownUnsubmittedAmendment(ExitAmendment amendment, ReconciliationLot lot,
                                                     String broker, String symbol) {
        if (amendment == null || amendment.replacementId() != null) return false;
        return compareAndReleaseExitAmendment(amendment, lot, broker, symbol);
    }

    private boolean compareAndReleaseExitAmendment(ExitAmendment amendment, ReconciliationLot lot,
                                                    String broker, String symbol) {
        if (amendment == null || lot == null || amendment.lotId() != lot.id()
                || !symbol.equals(lot.symbol()) || lot.entryClientId() == null || lot.entryTime() == null
                || lot.exitClientId() != null || lot.alreadySold() != 0
                || lot.observedTargetId() != null || lot.observedTargetQty() != 0 || lot.observedTargetPrice() != 0
                || !Double.isFinite(lot.quantity()) || lot.quantity() <= 0) return false;
        long stamp = lock.writeLock();
        try (var q = connection.prepareStatement("""
                DELETE FROM protected_exit_amendments
                WHERE lot_id=? AND parent_id=? AND take_profit_id=? AND stop_id=?
                  AND client_id=? AND replacement_id IS ? AND target_price=?
                  AND COALESCE(root_take_profit_id,take_profit_id)=?
                  AND EXISTS (SELECT 1 FROM trades t WHERE t.id=protected_exit_amendments.lot_id
                    AND t.status='OPEN' AND t.broker=? AND t.symbol=?
                    AND t.entry_client_order_id=? AND t.quantity=? AND t.entry_time=?
                    AND t.partial_qty_sold IS 0.0
                    AND t.observed_take_profit_id IS NULL
                    AND t.observed_take_profit_qty IS 0.0 AND COALESCE(t.observed_take_profit_avg_price,0)=0)
                  AND (SELECT COUNT(*) FROM trades t
                    WHERE t.broker=? COLLATE NOCASE AND t.symbol=? COLLATE NOCASE AND t.status='OPEN')=1
                  AND NOT EXISTS (SELECT 1 FROM broker_exit_intents x WHERE x.broker=? COLLATE NOCASE AND x.symbol=? COLLATE NOCASE)
                """)) {
            q.setLong(1, amendment.lotId());
            q.setString(2, amendment.parentId()); q.setString(3, amendment.takeProfitId());
            q.setString(4, amendment.stopId()); q.setString(5, amendment.clientId());
            q.setString(6, amendment.replacementId());
            q.setString(7, amendment.targetPrice()); q.setString(8, amendment.rootTakeProfitId());
            q.setString(9, broker); q.setString(10, symbol);
            q.setString(11, lot.entryClientId()); q.setDouble(12, lot.quantity());
            q.setString(13, lot.entryTime().toString());
            q.setString(14, broker); q.setString(15, symbol);
            q.setString(16, broker); q.setString(17, symbol);
            return q.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot release reconciled exit amendment", e);
        } finally { lock.unlockWrite(stamp); }
    }

    public record ReconciliationLot(long id, String symbol, Instant entryTime, double price, double quantity,
                                    double alreadySold, String entryClientId, String exitClientId,
                                    String observedTargetId, double observedTargetQty, double observedTargetPrice,
                                    String entryBrokerOrderId, boolean entryFillPending) {
        public ReconciliationLot(long id, String symbol, Instant entryTime, double price, double quantity,
                double alreadySold, String entryClientId, String exitClientId,
                String observedTargetId, double observedTargetQty, double observedTargetPrice) {
            this(id, symbol, entryTime, price, quantity, alreadySold, entryClientId, exitClientId,
                    observedTargetId, observedTargetQty, observedTargetPrice, null, false);
        }
        public ReconciliationLot(long id, String symbol, Instant entryTime, double price, double quantity,
                                 double alreadySold, String entryClientId, String exitClientId) {
            this(id, symbol, entryTime, price, quantity, alreadySold, entryClientId, exitClientId, null, 0, 0);
        }
    }

    private static final class AmbiguousReconciliationIdentity extends IllegalStateException {
        AmbiguousReconciliationIdentity() {
            super("Ambiguous broker or SELL intent identity on open reconciliation lot");
        }
    }

    public java.util.List<ReconciliationLot> openReconciliationLots(String broker) {
        long stamp = lock.readLock();
        try (var stmt = connection.prepareStatement("""
                SELECT t.id,t.symbol,t.entry_time,t.entry_price,t.quantity,coalesce(t.partial_qty_sold,0),
                       t.entry_client_order_id,x.client_order_id,t.observed_take_profit_id,
                       t.observed_take_profit_qty,t.observed_take_profit_avg_price,t.broker,
                       EXISTS (SELECT 1 FROM broker_exit_intents alias
                           WHERE alias.broker=t.broker COLLATE NOCASE AND alias.symbol=t.symbol COLLATE NOCASE
                             AND (alias.broker<>t.broker COLLATE BINARY OR alias.symbol<>t.symbol COLLATE BINARY)),
                       t.entry_broker_order_id,t.entry_fill_pending
                FROM trades t
                LEFT JOIN broker_exit_intents x ON x.trade_id=t.id AND x.broker=t.broker AND x.symbol=t.symbol
                WHERE (trim(t.broker)=? COLLATE NOCASE OR t.broker IS NULL OR trim(t.broker)='')
                  AND t.status='OPEN'
                """)) {
            stmt.setString(1, broker);
            var result = new java.util.ArrayList<ReconciliationLot>();
            try (var rows = stmt.executeQuery()) {
                while (rows.next()) {
                    // Never hide an ambiguous broker identity from the reconciliation
                    // scan. Exact identity is required before recovery, claim or booking.
                    if (!broker.equals(rows.getString(12)) || rows.getBoolean(13)) {
                        throw new AmbiguousReconciliationIdentity();
                    }
                    result.add(new ReconciliationLot(rows.getLong(1), rows.getString(2),
                            Instant.parse(rows.getString(3)), rows.getDouble(4), rows.getDouble(5),
                            rows.getDouble(6), rows.getString(7), rows.getString(8),
                            rows.getString(9), rows.getDouble(10), rows.getDouble(11),
                            rows.getString(14), rows.getBoolean(15)));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot load open lot identities", e);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    private static String reconciliationAmendmentCondition(ExitAmendment amendment) {
        return amendment == null
                ? " AND NOT EXISTS (SELECT 1 FROM protected_exit_amendments a WHERE a.lot_id=trades.id)"
                : """
                   AND EXISTS (SELECT 1 FROM protected_exit_amendments a WHERE a.lot_id=trades.id
                    AND a.parent_id=? AND a.take_profit_id=? AND a.stop_id=? AND a.client_id=?
                    AND a.replacement_id IS ? AND a.target_price=? AND COALESCE(a.root_take_profit_id,a.take_profit_id)=?)
                   """;
    }

    private static void bindReconciliationAmendment(java.sql.PreparedStatement stmt, int index,
                                                     ExitAmendment amendment) throws SQLException {
        if (amendment == null) return;
        stmt.setString(index++, amendment.parentId());
        stmt.setString(index++, amendment.takeProfitId());
        stmt.setString(index++, amendment.stopId());
        stmt.setString(index++, amendment.clientId());
        stmt.setString(index++, amendment.replacementId());
        stmt.setString(index++, amendment.targetPrice());
        stmt.setString(index, amendment.rootTakeProfitId());
    }

    /**
     * Save broker evidence without changing the lot's booked P&amp;L. Final bracket
     * reconciliation prices the whole lot from the two terminal broker legs.
     */
    public boolean checkpointPartialTakeProfit(String broker, ReconciliationLot lot, String orderId,
                                               double quantity, double averagePrice) {
        return checkpointPartialTakeProfit(broker, lot, orderId, quantity, averagePrice, null);
    }

    public boolean checkpointAmendedPartialTakeProfit(String broker, ReconciliationLot lot, ExitAmendment amendment,
                                                        String orderId, double quantity, double averagePrice) {
        if (lot == null || amendment == null || amendment.lotId() != lot.id()) return false;
        return checkpointPartialTakeProfit(broker, lot, orderId, quantity, averagePrice, amendment);
    }

    private boolean checkpointPartialTakeProfit(String broker, ReconciliationLot lot, String orderId,
                                                double quantity, double averagePrice, ExitAmendment amendment) {
        if (!validReconciliationLot(lot) || lot.entryClientId() == null || lot.entryClientId().isBlank()
                || lot.exitClientId() != null || orderId == null || orderId.isBlank()
                || (lot.observedTargetId() != null && !lot.observedTargetId().equals(orderId))
                || !Double.isFinite(quantity) || quantity <= 0 || quantity >= lot.quantity()
                || !Double.isFinite(averagePrice) || averagePrice <= 0) return false;
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement("""
                UPDATE trades SET observed_take_profit_id=?, observed_take_profit_qty=?,
                    observed_take_profit_avg_price=?
                WHERE id=? AND broker=? AND symbol=? AND status='OPEN' AND entry_client_order_id=?
                  AND quantity=? AND entry_time=? AND entry_price=? AND COALESCE(partial_qty_sold,0)=0
                  AND observed_take_profit_id IS ?
                  AND observed_take_profit_qty=? AND observed_take_profit_avg_price IS ?
                  AND (SELECT count(*) FROM trades WHERE symbol=? COLLATE NOCASE
                        AND broker=? COLLATE NOCASE AND status='OPEN')=1
                  AND NOT EXISTS (SELECT 1 FROM broker_exit_intents x
                        WHERE x.broker=trades.broker COLLATE NOCASE AND x.symbol=trades.symbol COLLATE NOCASE)
                """ + reconciliationAmendmentCondition(amendment))) {
            stmt.setString(1, orderId);
            stmt.setDouble(2, quantity);
            stmt.setDouble(3, averagePrice);
            stmt.setLong(4, lot.id());
            stmt.setString(5, broker);
            stmt.setString(6, lot.symbol());
            stmt.setString(7, lot.entryClientId());
            stmt.setDouble(8, lot.quantity());
            stmt.setString(9, lot.entryTime().toString());
            stmt.setDouble(10, lot.price());
            // Compare decimal proceeds, then atomically require the same checkpoint.
            // A caller may still hold a lot snapshot from before the previous fill.
            try (var read = connection.prepareStatement(
                    "SELECT observed_take_profit_id, observed_take_profit_qty, observed_take_profit_avg_price FROM trades WHERE id=?")) {
                read.setLong(1, lot.id());
                try (var row = read.executeQuery()) {
                    if (!row.next()) return false;
                    String previousId = row.getString(1);
                    double previous = row.getDouble(2);
                    if (row.wasNull() || !Double.isFinite(previous) || previous < 0 || previous > quantity) return false;
                    double price = row.getDouble(3);
                    boolean missing = row.wasNull();
                    if (previous < lot.observedTargetQty()) return false;
                    if (previous > 0) {
                        if (!orderId.equals(previousId) || missing || !Double.isFinite(price) || price <= 0) return false;
                        var before = java.math.BigDecimal.valueOf(previous).multiply(java.math.BigDecimal.valueOf(price));
                        if (lot.observedTargetQty() > 0) {
                            var snapshotProceeds = java.math.BigDecimal.valueOf(lot.observedTargetQty())
                                    .multiply(java.math.BigDecimal.valueOf(lot.observedTargetPrice()));
                            if (before.compareTo(snapshotProceeds) != Double.compare(previous, lot.observedTargetQty())) {
                                return false;
                            }
                        }
                        var after = java.math.BigDecimal.valueOf(quantity).multiply(java.math.BigDecimal.valueOf(averagePrice));
                        if (after.compareTo(before) != Double.compare(quantity, previous)) return false;
                    } else if (previousId != null || (!missing && price != 0)) {
                        // Never silently normalize a malformed half-present checkpoint.
                        return false;
                    }
                    stmt.setString(11, previousId);
                    stmt.setDouble(12, previous);
                    if (missing) stmt.setNull(13, java.sql.Types.REAL);
                    else stmt.setDouble(13, price);
                }
            }
            stmt.setString(14, lot.symbol());
            stmt.setString(15, broker);
            bindReconciliationAmendment(stmt, 16, amendment);
            return stmt.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot checkpoint broker take-profit evidence", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    private static boolean validReconciliationLot(ReconciliationLot lot) {
        if (lot == null || lot.entryTime() == null || lot.symbol() == null || lot.symbol().isBlank()
                || lot.alreadySold() != 0 || !Double.isFinite(lot.price()) || lot.price() <= 0
                || !Double.isFinite(lot.quantity()) || lot.quantity() <= 0
                || (lot.entryClientId() != null && lot.entryClientId().isBlank())
                || (lot.exitClientId() != null && lot.exitClientId().isBlank())) return false;
        if (lot.observedTargetId() == null) {
            return lot.observedTargetQty() == 0 && lot.observedTargetPrice() == 0;
        }
        return !lot.observedTargetId().isBlank() && lot.entryClientId() != null && lot.exitClientId() == null
                && Double.isFinite(lot.observedTargetQty()) && lot.observedTargetQty() > 0
                && lot.observedTargetQty() < lot.quantity()
                && Double.isFinite(lot.observedTargetPrice()) && lot.observedTargetPrice() > 0;
    }

    public boolean closeReconciledLot(String broker, ReconciliationLot lot, Instant filledAt, double fillPrice) {
        return closeReconciledLot(broker, lot, filledAt, fillPrice, null);
    }

    public boolean closeReconciledLot(String broker, ReconciliationLot lot, Instant filledAt,
            double fillPrice, String legacyEntryId) {
        return closeReconciledLot(broker, lot, filledAt, fillPrice, legacyEntryId, null);
    }

    public boolean closeReconciledAmendedLot(String broker, ReconciliationLot lot, ExitAmendment amendment,
                                             Instant filledAt, double fillPrice) {
        if (lot == null || amendment == null || amendment.lotId() != lot.id()) return false;
        return closeReconciledLot(broker, lot, filledAt, fillPrice, null, amendment);
    }

    private boolean closeReconciledLot(String broker, ReconciliationLot lot, Instant filledAt,
                                       double fillPrice, String legacyEntryId, ExitAmendment amendment) {
        if (!validReconciliationLot(lot) || filledAt == null || filledAt.isBefore(lot.entryTime())
                || !Double.isFinite(fillPrice) || fillPrice <= 0
                || (legacyEntryId != null && (legacyEntryId.isBlank() || lot.entryClientId() != null
                        || lot.exitClientId() != null || lot.observedTargetId() != null))
                || (amendment != null && (lot.entryClientId() == null || lot.exitClientId() != null))) return false;
        boolean unlinkedHistory = lot.entryClientId() == null && lot.exitClientId() == null
                && legacyEntryId == null;
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement("""
                UPDATE trades SET exit_time=?, exit_price=?, pnl=(?-entry_price)*quantity,
                    status='CLOSED', exit_reason='reconciliation', entry_client_order_id=COALESCE(entry_client_order_id, ?)
                WHERE id=? AND broker=? AND symbol=? AND status='OPEN' AND quantity=? AND coalesce(partial_qty_sold,0)=0
                  AND entry_client_order_id IS ? AND entry_time=? AND entry_price=?
                  AND observed_take_profit_id IS ? AND observed_take_profit_qty=?
                  AND COALESCE(observed_take_profit_avg_price,0)=?
                  AND (SELECT count(*) FROM trades WHERE symbol=? COLLATE NOCASE
                        AND broker=? COLLATE NOCASE AND status='OPEN')=1
                  AND (SELECT count(*) FROM broker_exit_intents x
                        WHERE x.broker=trades.broker COLLATE NOCASE AND x.symbol=trades.symbol COLLATE NOCASE)=?
                  AND (? IS NULL OR EXISTS (SELECT 1 FROM broker_exit_intents x
                        WHERE x.trade_id=trades.id AND x.broker=trades.broker AND x.symbol=trades.symbol
                          AND x.client_order_id=? AND x.quantity=trades.quantity))
                  AND (?=0 OR NOT EXISTS (SELECT 1 FROM broker_entry_intents e
                        WHERE e.broker=trades.broker COLLATE NOCASE AND e.symbol=trades.symbol COLLATE NOCASE))
                  AND (? IS NULL OR (entry_client_order_id IS NULL
                      AND EXISTS (SELECT 1 FROM broker_entry_intents e
                                  WHERE e.broker=trades.broker AND e.symbol=trades.symbol
                                    AND e.client_order_id=? AND e.state='ACKNOWLEDGED' AND e.intended_qty=trades.quantity)
                      AND NOT EXISTS (SELECT 1 FROM trades t WHERE t.entry_client_order_id=?)
                      AND (SELECT count(*) FROM broker_entry_intents e
                            WHERE e.broker=trades.broker COLLATE NOCASE
                              AND e.symbol=trades.symbol COLLATE NOCASE)=1))
                """ + reconciliationAmendmentCondition(amendment))) {
            stmt.setString(1, filledAt.toString());
            stmt.setDouble(2, fillPrice);
            stmt.setDouble(3, fillPrice);
            stmt.setString(4, legacyEntryId);
            stmt.setLong(5, lot.id());
            stmt.setString(6, broker);
            stmt.setString(7, lot.symbol());
            stmt.setDouble(8, lot.quantity());
            stmt.setString(9, lot.entryClientId());
            stmt.setString(10, lot.entryTime().toString());
            stmt.setDouble(11, lot.price());
            stmt.setString(12, lot.observedTargetId());
            stmt.setDouble(13, lot.observedTargetQty());
            stmt.setDouble(14, lot.observedTargetPrice());
            stmt.setString(15, lot.symbol());
            stmt.setString(16, broker);
            stmt.setInt(17, lot.exitClientId() == null ? 0 : 1);
            stmt.setString(18, lot.exitClientId());
            stmt.setString(19, lot.exitClientId());
            stmt.setInt(20, unlinkedHistory ? 1 : 0);
            stmt.setString(21, legacyEntryId);
            stmt.setString(22, legacyEntryId);
            stmt.setString(23, legacyEntryId);
            bindReconciliationAmendment(stmt, 24, amendment);
            return stmt.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot close reconciled lot", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Local, immutable identity of the original fully-held lot at a fresh
     * urgent-exit attempt. This is NOT persisted restart authorization.
     */
    public record UrgentRetryOwner(long lotId, String entryClientId, double quantity, Instant entryTime) {
        public UrgentRetryOwner {
            if (lotId <= 0 || entryClientId == null || entryClientId.isBlank() || entryTime == null
                    || !Double.isFinite(quantity) || quantity <= 0) {
                throw new IllegalArgumentException("Invalid urgent retry owner");
            }
        }

        public boolean matches(ReconciliationLot lot) {
            return lot != null && lotId == lot.id() && entryClientId.equals(lot.entryClientId())
                    && entryTime.equals(lot.entryTime()) && quantity == lot.quantity() && lot.alreadySold() == 0
                    && lot.observedTargetId() == null && lot.observedTargetQty() == 0
                    && lot.observedTargetPrice() == 0;
        }
    }

    /** Capture once before the original attempted full exit, never at retry/restart. */
    public UrgentRetryOwner captureUrgentRetryOwner(String broker, String symbol, double quantity) {
        if (!Double.isFinite(quantity) || quantity <= 0) return null;
        final java.util.List<ReconciliationLot> lots;
        try {
            lots = openReconciliationLots(broker).stream().filter(l -> symbol.equalsIgnoreCase(l.symbol())).toList();
        } catch (AmbiguousReconciliationIdentity ambiguous) {
            // Preserve the owner-capture contract: ambiguity grants no token.
            return null;
        }
        if (lots.size() != 1) return null;
        var lot = lots.getFirst();
        if (!symbol.equals(lot.symbol()) || lot.entryClientId() == null || lot.entryClientId().isBlank()
                || lot.quantity() != quantity) return null;
        var owner = new UrgentRetryOwner(lot.id(), lot.entryClientId(), quantity, lot.entryTime());
        return owner.matches(lot) && hasOpenUrgentRetryOwner(broker, symbol, owner) ? owner : null;
    }

    // Same strict local owner condition for claim, later intent verification,
    // consume and booking. Never select a newer same-symbol lot at retry time.
    private static final String OWNED_OPEN_URGENT_LOT = """
        EXISTS (SELECT 1 FROM trades t WHERE t.id=? AND t.broker=? AND t.symbol=? AND t.status='OPEN'
                AND t.entry_client_order_id=? AND t.quantity=? AND t.entry_time=? AND t.partial_qty_sold IS 0.0
                AND t.observed_take_profit_id IS NULL AND t.observed_take_profit_qty IS 0.0
                AND COALESCE(t.observed_take_profit_avg_price,0)=0
                AND (SELECT COUNT(*) FROM trades l WHERE l.broker=t.broker COLLATE NOCASE
                        AND l.symbol=t.symbol COLLATE NOCASE AND l.status='OPEN')=1
                AND NOT EXISTS (SELECT 1 FROM broker_exit_intents variant
                    WHERE variant.broker=t.broker COLLATE NOCASE AND variant.symbol=t.symbol COLLATE NOCASE
                        AND (variant.broker<>t.broker COLLATE BINARY OR variant.symbol<>t.symbol COLLATE BINARY)))
        """;

    private static void bindUrgentRetryOwner(java.sql.PreparedStatement stmt, int index,
            String broker, String symbol, UrgentRetryOwner owner) throws SQLException {
        stmt.setLong(index++, owner.lotId());
        stmt.setString(index++, broker);
        stmt.setString(index++, symbol);
        stmt.setString(index++, owner.entryClientId());
        stmt.setDouble(index++, owner.quantity());
        stmt.setString(index, owner.entryTime().toString());
    }

    public boolean hasOpenUrgentRetryOwner(String broker, String symbol, UrgentRetryOwner owner) {
        if (owner == null) return false;
        long stamp = lock.readLock();
        try (var stmt = connection.prepareStatement("SELECT " + OWNED_OPEN_URGENT_LOT)) {
            bindUrgentRetryOwner(stmt, 1, broker, symbol, owner);
            try (var row = stmt.executeQuery()) { return row.next() && row.getBoolean(1); }
        } catch (SQLException unavailable) {
            throw new IllegalStateException("Cannot verify original urgent retry lot", unavailable);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    public boolean matchesUrgentExitIntent(String broker, String symbol, String clientId, UrgentRetryOwner owner) {
        if (owner == null) return false;
        long stamp = lock.readLock();
        try (var stmt = connection.prepareStatement("""
                SELECT 1 FROM broker_exit_intents x WHERE x.broker=? AND x.symbol=? AND x.client_order_id=?
                  AND x.trade_id=? AND x.quantity=?
                  AND NOT EXISTS (SELECT 1 FROM protected_exit_amendments a WHERE a.lot_id=x.trade_id)
                  AND
                """ + OWNED_OPEN_URGENT_LOT)) {
            stmt.setString(1, broker);
            stmt.setString(2, symbol);
            stmt.setString(3, clientId);
            stmt.setLong(4, owner.lotId());
            stmt.setDouble(5, owner.quantity());
            bindUrgentRetryOwner(stmt, 6, broker, symbol, owner);
            try (var row = stmt.executeQuery()) { return row.next(); }
        } catch (SQLException unavailable) {
            throw new IllegalStateException("Cannot verify urgent SELL ownership", unavailable);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /** Only book the exact owned lot and exact already-consumed SELL; no symbol-wide close. */
    public boolean closeOwnedUrgentExit(String broker, String symbol, String clientId,
            UrgentRetryOwner owner, Instant filledAt, double fillPrice) {
        return closeOwnedExit(broker, symbol, clientId, owner, filledAt, fillPrice, "urgent_exit");
    }

    public boolean closeOwnedEodExit(String broker, String symbol, String clientId,
            UrgentRetryOwner owner, Instant filledAt, double fillPrice) {
        return closeOwnedExit(broker, symbol, clientId, owner, filledAt, fillPrice, "eod_cleanup");
    }

    private boolean closeOwnedExit(String broker, String symbol, String clientId,
            UrgentRetryOwner owner, Instant filledAt, double fillPrice, String exitReason) {
        if (owner == null || filledAt == null || filledAt.isBefore(owner.entryTime())
                || !Double.isFinite(fillPrice) || fillPrice <= 0) return false;
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement("""
                UPDATE trades SET exit_time=?, exit_price=?, pnl=(?-entry_price)*quantity,
                    status='CLOSED', exit_reason=?
                WHERE id=? AND EXISTS (SELECT 1 FROM broker_exit_intents x
                  WHERE x.trade_id=trades.id AND x.broker=trades.broker AND x.symbol=trades.symbol
                    AND x.client_order_id=? AND x.quantity=trades.quantity AND x.state='CONSUMED')
                  AND julianday(entry_time) <= julianday(?)
                  AND NOT EXISTS (SELECT 1 FROM protected_exit_amendments a WHERE a.lot_id=trades.id)
                  AND
                """ + OWNED_OPEN_URGENT_LOT)) {
            stmt.setString(1, filledAt.toString());
            stmt.setDouble(2, fillPrice);
            stmt.setDouble(3, fillPrice);
            stmt.setString(4, exitReason);
            stmt.setLong(5, owner.lotId());
            stmt.setString(6, clientId);
            stmt.setString(7, filledAt.toString());
            bindUrgentRetryOwner(stmt, 8, broker, symbol, owner);
            return stmt.executeUpdate() == 1;
        } catch (SQLException unavailable) {
            throw new IllegalStateException("Cannot book owned SELL", unavailable);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public record BrokerExitIntent(String clientOrderId, double quantity, String state) {}

    // Negative-only gate: never use a case/space alias or an unknown broker to
    // grant SELL authority. Canonical rows still require all exact claim checks.
    private static final String UNAMBIGUOUS_BROKER_EXIT_IDENTITY = """
            NOT EXISTS (SELECT 1 FROM (SELECT ? AS broker, ? AS symbol) requested
              WHERE requested.broker IS NULL OR requested.symbol IS NULL
                 OR requested.broker='' OR requested.symbol=''
                 OR trim(requested.broker, ' ' || char(9,10,11,12,13)) IS NOT requested.broker COLLATE BINARY
                 OR trim(requested.symbol, ' ' || char(9,10,11,12,13)) IS NOT requested.symbol COLLATE BINARY
                 OR EXISTS (SELECT 1 FROM broker_exit_intents variant
                      WHERE trim(variant.broker)=requested.broker COLLATE NOCASE
                        AND trim(variant.symbol)=requested.symbol COLLATE NOCASE
                        AND (variant.broker IS NOT requested.broker COLLATE BINARY
                             OR variant.symbol IS NOT requested.symbol COLLATE BINARY))
                 OR EXISTS (SELECT 1 FROM trades variant
                      WHERE variant.status='OPEN' AND trim(variant.symbol)=requested.symbol COLLATE NOCASE
                        AND (trim(variant.broker)=requested.broker COLLATE NOCASE
                             OR variant.broker IS NULL OR trim(variant.broker)='')
                        AND (variant.broker IS NOT requested.broker COLLATE BINARY
                             OR variant.symbol IS NOT requested.symbol COLLATE BINARY))
                 OR EXISTS (SELECT 1 FROM protected_exit_amendments a JOIN trades t ON t.id=a.lot_id
                      WHERE t.status='OPEN' AND trim(t.symbol)=requested.symbol COLLATE NOCASE
                        AND (trim(t.broker)=requested.broker COLLATE NOCASE
                             OR t.broker IS NULL OR trim(t.broker)='')))
            """;

    /** Deny-only check before generic durable SELL processing; never provides ownership. */
    public boolean hasAmbiguousBrokerExitIntentIdentity(String broker, String symbol) {
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement("SELECT NOT " + UNAMBIGUOUS_BROKER_EXIT_IDENTITY)) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            try (var rows = ps.executeQuery()) {
                return !rows.next() || rows.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot verify durable SELL identity", e);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /**
     * Claim an exit only when the direct-close path can account for the whole lot.
     * A broker-native partial exit must be reconciled before submitting a direct residual SELL.
     */
    public boolean claimBrokerExitIntent(String broker, String symbol, String id, double quantity) {
        return claimBrokerExitIntent(broker, symbol, id, quantity, null);
    }

    public boolean claimBrokerExitIntent(String broker, String symbol, String id, double quantity, UrgentRetryOwner owner) {
        if (owner != null && owner.quantity() != quantity) return false;
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement("""
            INSERT OR IGNORE INTO broker_exit_intents(broker,symbol,client_order_id,quantity,state,trade_id)
            SELECT ?,?,?,?, 'SUBMITTING', (SELECT CASE WHEN COUNT(*)=1 THEN MIN(id) END FROM trades
                    WHERE broker=? AND symbol=? AND status='OPEN')
            WHERE NOT EXISTS (SELECT COUNT(*) FROM trades t WHERE t.broker=? AND t.symbol=? AND t.status='OPEN'
                    HAVING COUNT(*)=0
                        OR SUM(CASE WHEN t.observed_take_profit_id IS NOT NULL
                                     OR t.observed_take_profit_qty IS NOT 0.0
                                     OR COALESCE(t.observed_take_profit_avg_price,0)<>0 THEN 1 ELSE 0 END)>0
                        OR ABS(SUM(t.quantity-COALESCE(t.partial_qty_sold,0))-?)>0.0000001)
            """ + " AND " + UNAMBIGUOUS_BROKER_EXIT_IDENTITY
                    + (owner == null ? "" : " AND " + OWNED_OPEN_URGENT_LOT))) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            ps.setString(3, id);
            ps.setDouble(4, quantity);
            ps.setString(5, broker);
            ps.setString(6, symbol);
            ps.setString(7, broker);
            ps.setString(8, symbol);
            ps.setDouble(9, quantity);
            ps.setString(10, broker);
            ps.setString(11, symbol);
            if (owner != null) bindUrgentRetryOwner(ps, 12, broker, symbol, owner);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot persist SELL intent, refusing broker order", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public BrokerExitIntent getBrokerExitIntent(String broker, String symbol) {
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement("""
            SELECT client_order_id, quantity, state FROM broker_exit_intents
            WHERE broker=? AND symbol=?
            """)) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? new BrokerExitIntent(rs.getString(1), rs.getDouble(2), rs.getString(3)) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot retrieve durable SELL intent", e);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    public void checkpointPartialSell(String broker, String symbol, String id, double quantity, double averagePrice) {
        if (!Double.isFinite(quantity) || quantity <= 0) {
            throw new IllegalArgumentException("Invalid cumulative partial SELL quantity");
        }
        long stamp = lock.writeLock();
        try (var stmt = connection.prepareStatement("""
                UPDATE broker_exit_intents
                   SET observed_fill_qty=?, observed_fill_avg_price=?
                 WHERE broker=? AND symbol=? AND client_order_id=? AND state<>'CONSUMED'
                   AND (observed_fill_qty<? OR
                        (observed_fill_qty=? AND observed_fill_avg_price IS NULL AND ? IS NOT NULL))
                   AND quantity>?
                """)) {
            stmt.setDouble(1, quantity);
            Double price = Double.isFinite(averagePrice) && averagePrice > 0 ? averagePrice : null;
            stmt.setObject(2, price, Types.REAL);
            stmt.setString(3, broker);
            stmt.setString(4, symbol);
            stmt.setString(5, id);
            stmt.setDouble(6, quantity);
            stmt.setDouble(7, quantity);
            stmt.setObject(8, price, Types.REAL);
            stmt.setDouble(9, quantity);
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot persist cumulative partial SELL execution", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Mark a confirmed SELL fill as consumed exactly once. A second caller must
     * never reuse that same broker execution as its own successful SELL.
     */
    public boolean consumeBrokerExitFill(String broker, String symbol, String id) {
        return consumeBrokerExitFill(broker, symbol, id, null);
    }

    public boolean consumeBrokerExitFill(String broker, String symbol, String id, UrgentRetryOwner owner) {
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement("""
            UPDATE broker_exit_intents SET state = 'CONSUMED'
            WHERE broker = ? AND symbol = ? AND client_order_id = ?
              AND state <> 'CONSUMED'
            """ + (owner == null ? " AND " + UNAMBIGUOUS_BROKER_EXIT_IDENTITY
                    : " AND trade_id=? AND quantity=? AND " + OWNED_OPEN_URGENT_LOT))) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            ps.setString(3, id);
            if (owner == null) {
                ps.setString(4, broker);
                ps.setString(5, symbol);
            } else {
                ps.setLong(4, owner.lotId());
                ps.setDouble(5, owner.quantity());
                bindUrgentRetryOwner(ps, 6, broker, symbol, owner);
            }
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot atomically consume confirmed broker SELL fill", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public void releaseBrokerExitIntent(String broker, String symbol, String id) {
        releaseBrokerExitIntent(broker, symbol, id, false);
    }

    public void releaseUnfilledBrokerExitIntent(String broker, String symbol, String id) {
        releaseBrokerExitIntent(broker, symbol, id, true);
    }

    /**
     * The caller must own this exact newly claimed intent and have definitive
     * local proof the deadline prevented submission before the delegate call.
     * No release on unknown broker/transport outcomes.
     */
    public boolean releaseLocallyUnsubmittedBrokerExitIntent(String broker, String symbol, String clientId) {
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement("""
            DELETE FROM broker_exit_intents WHERE broker=? AND symbol=? AND client_order_id=?
              AND state='SUBMITTING' AND observed_fill_qty=0 AND observed_fill_avg_price IS NULL
            """)) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            ps.setString(3, clientId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot release locally unsubmitted SELL intent", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    private void releaseBrokerExitIntent(String broker, String symbol, String id, boolean requireUnfilled) {
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement("""
            DELETE FROM broker_exit_intents WHERE broker=? AND symbol=? AND client_order_id=?
              AND (?=0 OR (observed_fill_qty=0 AND state<>'CONSUMED'))
            """)) {
            ps.setString(1, broker);
            ps.setString(2, symbol);
            ps.setString(3, id);
            ps.setBoolean(4, requireUnfilled);
            if (ps.executeUpdate() != 1) throw new IllegalStateException("SELL intent missing or contains execution evidence");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot release durable SELL intent", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    // ── bot_state persistence ────────────────────────────────────────────────

    /** Counts reflect the end time of a profile cycle, including early returns before a scan. */
    public record EvaluationBucket(Instant bucketStart, String broker, String profile, int completedCycles,
            int failedCycles, int evaluated, int holds, int dataSkips, int staleBars, int symbolErrors,
            Instant lastCompleted) {}

    public record ScanDetail(Instant end, int buys, int sells, int attempts, String outcome, String reasons) {}

    public record SessionSnapshot(java.util.List<EvaluationBucket> buckets, java.util.List<ScanDetail> details) {}

    /** Keep cycle writers out until both parts of the session have been materialized. */
    public SessionSnapshot sessionSnapshot(String broker, Instant from, Instant until) {
        long stamp = lock.readLock();
        try {
            return new SessionSnapshot(readBucketsLocked(from, until), readScanDetailsLocked(broker, from, until));
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /** Bounded read of the newest primary-profile detail in the requested session. */
    public java.util.Optional<ScanDetail> latestScanDetail(String broker, Instant from, Instant until) {
        long stamp = lock.readLock();
        try (var q = connection.prepareStatement("""
                SELECT ended_ms,buys,sells,attempts,outcome,reasons FROM scan_details
                WHERE ended_ms>=? AND ended_ms<? AND lower(broker)=lower(?) AND lower(profile)=lower(?)
                ORDER BY ended_ms DESC,rowid DESC LIMIT 1
                """)) {
            q.setLong(1, from.toEpochMilli());
            q.setLong(2, until.toEpochMilli());
            q.setString(3, broker);
            q.setString(4, broker);
            try (var r = q.executeQuery()) {
                if (!r.next()) return java.util.Optional.empty();
                return java.util.Optional.of(new ScanDetail(Instant.ofEpochMilli(r.getLong(1)),
                        r.getInt(2), r.getInt(3), r.getInt(4), r.getString(5), r.getString(6)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read latest scan detail", e);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    private java.util.List<ScanDetail> readScanDetailsLocked(String broker, Instant from, Instant until) {
        try (var q = connection.prepareStatement("""
                SELECT ended_ms,buys,sells,attempts,outcome,reasons FROM scan_details
                WHERE ended_ms>=? AND ended_ms<? AND lower(broker)=lower(?) AND lower(profile)=lower(?)
                ORDER BY ended_ms,rowid
                """)) {
            q.setLong(1, from.toEpochMilli());
            q.setLong(2, until.toEpochMilli());
            q.setString(3, broker);
            q.setString(4, broker);
            var result = new java.util.ArrayList<ScanDetail>();
            try (var r = q.executeQuery()) {
                while (r.next()) result.add(new ScanDetail(Instant.ofEpochMilli(r.getLong(1)),
                    r.getInt(2), r.getInt(3), r.getInt(4), r.getString(5), r.getString(6)));
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read scan details", e);
        }
    }

    private long lastTelemetryPruneDay = Long.MIN_VALUE;

    public void recordEvaluationCycle(String broker, String profile, Instant end, boolean completed,
            int evaluated, int holds, int dataSkips, int staleBars, int symbolErrors) {
        recordEvaluationCycle(broker, profile, end, completed, evaluated, holds, dataSkips, staleBars, symbolErrors, null);
    }

    public void recordEvaluationCycle(String broker, String profile, Instant end, boolean completed,
            int evaluated, int holds, int dataSkips, int staleBars, int symbolErrors, ScanDetail detail) {
        long seconds = end.getEpochSecond();
        long bucket = Math.floorDiv(seconds, 300) * 300;
        long day = Math.floorDiv(seconds, 86400);
        long stamp = lock.writeLock();
        try (var insert = connection.prepareStatement("""
                INSERT INTO evaluation_buckets
                    (bucket_start,broker,profile,completed,failed,evaluated,holds,data_skips,stale_bars,symbol_errors,last_completed_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(bucket_start,broker,profile) DO UPDATE SET
                    completed=completed+excluded.completed, failed=failed+excluded.failed,
                    evaluated=evaluated+excluded.evaluated, holds=holds+excluded.holds,
                    data_skips=data_skips+excluded.data_skips, stale_bars=stale_bars+excluded.stale_bars,
                    symbol_errors=symbol_errors+excluded.symbol_errors,
                    last_completed_ms=CASE WHEN excluded.last_completed_ms IS NULL THEN last_completed_ms
                        WHEN last_completed_ms IS NULL THEN excluded.last_completed_ms
                        ELSE MAX(last_completed_ms,excluded.last_completed_ms) END
                """)) {
            insert.setLong(1, bucket);
            insert.setString(2, broker);
            insert.setString(3, profile);
            insert.setInt(4, completed ? 1 : 0);
            insert.setInt(5, completed ? 0 : 1);
            insert.setInt(6, evaluated);
            insert.setInt(7, holds);
            insert.setInt(8, dataSkips);
            insert.setInt(9, staleBars);
            insert.setInt(10, symbolErrors);
            if (completed) insert.setLong(11, end.toEpochMilli());
            else insert.setNull(11, Types.BIGINT);
            insert.executeUpdate();
            // The original buckets remain authoritative. A missing detail row is reported as partial coverage.
            if (detail != null) {
                try (var q = connection.prepareStatement("""
                        INSERT INTO scan_details(ended_ms,broker,profile,buys,sells,attempts,outcome,reasons)
                        VALUES (?,?,?,?,?,?,?,?)
                        """)) {
                    q.setLong(1, end.toEpochMilli());
                    q.setString(2, broker);
                    q.setString(3, profile);
                    q.setInt(4, detail.buys());
                    q.setInt(5, detail.sells());
                    q.setInt(6, detail.attempts());
                    q.setString(7, detail.outcome());
                    q.setString(8, detail.reasons());
                    q.executeUpdate();
                }
            }
            if (day != lastTelemetryPruneDay) {
                try (var purge = connection.prepareStatement("DELETE FROM scan_details WHERE ended_ms < ?")) {
                    purge.setLong(1, (day - 90) * 86400000L);
                    purge.executeUpdate();
                }
                try (var prune = connection.prepareStatement("DELETE FROM evaluation_buckets WHERE bucket_start < ?")) {
                    prune.setLong(1, (day - 90) * 86400);
                    prune.executeUpdate();
                    lastTelemetryPruneDay = day;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to persist evaluation counts", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public java.util.List<EvaluationBucket> loadEvaluationBuckets(Instant fromInclusive, Instant toExclusive) {
        long stamp = lock.readLock();
        try {
            return readBucketsLocked(fromInclusive, toExclusive);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    private java.util.List<EvaluationBucket> readBucketsLocked(Instant fromInclusive, Instant toExclusive) {
        try (var query = connection.prepareStatement("""
                SELECT bucket_start,broker,profile,completed,failed,evaluated,holds,data_skips,stale_bars,
                       symbol_errors,last_completed_ms
                FROM evaluation_buckets WHERE bucket_start >= ? AND bucket_start < ?
                ORDER BY bucket_start,broker,profile
                """)) {
            query.setLong(1, fromInclusive.getEpochSecond() + (fromInclusive.getNano() == 0 ? 0 : 1));
            query.setLong(2, toExclusive.getEpochSecond() + (toExclusive.getNano() == 0 ? 0 : 1));
            var result = new java.util.ArrayList<EvaluationBucket>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    long millis = rows.getLong(11);
                    Instant last = rows.wasNull() ? null : Instant.ofEpochMilli(millis);
                    result.add(new EvaluationBucket(Instant.ofEpochSecond(rows.getLong(1)), rows.getString(2),
                            rows.getString(3), rows.getInt(4), rows.getInt(5), rows.getInt(6),
                            rows.getInt(7), rows.getInt(8), rows.getInt(9), rows.getInt(10), last));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to read evaluation counts", e);
        }
    }

    /** Upsert a single key into bot_state. Value is JSON or a plain number string. */
    public void saveBotState(String key, String value) {
        String sql = """
            INSERT INTO bot_state (key, value, updated_at)
            VALUES (?, ?, datetime('now'))
            ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at
            """;
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            logger.warn("saveBotState failed for key '{}': {}", key, e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** Load a single key. Returns null if missing. */
    public String loadBotState(String key) {
        String sql = "SELECT value FROM bot_state WHERE key = ?";
        long stamp = lock.tryOptimisticRead();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, key);
            try (var rs = ps.executeQuery()) {
                String result = rs.next() ? rs.getString("value") : null;
                if (lock.validate(stamp)) return result;
            }
        } catch (SQLException e) {
            logger.warn("loadBotState failed for key '{}': {}", key, e.getMessage());
        }
        // Fallback to read lock
        stamp = lock.readLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, key);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("value") : null;
            }
        } catch (SQLException e) {
            logger.warn("loadBotState (read-lock) failed for key '{}': {}", key, e.getMessage());
            return null;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /** Load all keys matching a prefix. Returns a map of key → value. */
    public java.util.Map<String, String> loadBotStateWithPrefix(String prefix) {
        String sql = "SELECT key, value FROM bot_state WHERE key LIKE ?";
        var result = new java.util.HashMap<String, String>();
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, prefix + "%");
            try (var rs = ps.executeQuery()) {
                while (rs.next()) result.put(rs.getString("key"), rs.getString("value"));
            }
        } catch (SQLException e) {
            logger.warn("loadBotStateWithPrefix failed for prefix '{}': {}", prefix, e.getMessage());
        } finally {
            lock.unlockRead(stamp);
        }
        return result;
    }

    /** Delete a single key (e.g., when cooldown expires naturally). */
    public void deleteBotState(String key) {
        String sql = "DELETE FROM bot_state WHERE key = ?";
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.executeUpdate();
        } catch (SQLException e) {
            logger.warn("deleteBotState failed for key '{}': {}", key, e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    // ── exit_reason / entry_reason ───────────────────────────────────────────

    /**
     * Overload of closeTrade that also stamps the exit_reason on every closed lot.
     * Call this instead of the 5-arg version whenever the reason is known at the call site.
     */
    public void closeTrade(String symbol, Instant exitTime, double exitPrice, double pnl,
                           String broker, String exitReason) {
        record Lot(int id, double entryPrice, double quantity, double partialQtySold, double partialPnl) {
            /** Final-exit P&L: only the shares still held, plus proceeds already banked by partial exits. */
            double pnlAt(double exitPrice) {
                return (exitPrice - entryPrice) * Math.max(0.0, quantity - partialQtySold) + partialPnl;
            }
        }
        String selectSql = "SELECT id, entry_price, quantity, COALESCE(partial_qty_sold, 0) AS pqs, " +
                           "COALESCE(partial_pnl, 0) AS ppnl FROM trades " +
                           "WHERE symbol = ? AND broker = ? AND status = 'OPEN'";
        String updateSql = "UPDATE trades SET exit_time = ?, exit_price = ?, pnl = ?, " +
                           "status = 'CLOSED', exit_reason = ? WHERE id = ?";
        long stamp = lock.writeLock();
        try {
            var lots = new java.util.ArrayList<Lot>();
            try (var sel = connection.prepareStatement(selectSql)) {
                sel.setString(1, symbol);
                sel.setString(2, broker);
                try (var rs = sel.executeQuery()) {
                    while (rs.next()) {
                        lots.add(new Lot(rs.getInt("id"), rs.getDouble("entry_price"), rs.getDouble("quantity"),
                                rs.getDouble("pqs"), rs.getDouble("ppnl")));
                    }
                }
            }
            if (lots.isEmpty()) {
                logger.warn("closeTrade(reason): no open trade found for {}", symbol);
                return;
            }
            try (var upd = connection.prepareStatement(updateSql)) {
                for (Lot lot : lots) {
                    double lotPnl = lot.pnlAt(exitPrice);
                    upd.setString(1, exitTime.toString());
                    upd.setDouble(2, exitPrice);
                    upd.setDouble(3, lotPnl);
                    upd.setString(4, exitReason);
                    upd.setInt(5, lot.id());
                    upd.addBatch();
                }
                upd.executeBatch();
            }
            logger.atInfo()
                .addKeyValue("symbol", symbol)
                .addKeyValue("exitPrice", exitPrice)
                .addKeyValue("exitReason", exitReason)
                .log("[TRADE_CLOSE] Trade closed");
        } catch (SQLException e) {
            logger.error("closeTrade(reason) failed for {}", symbol, e);
            // StampedLock is not reentrant. Calling the other closeTrade
            // overload here can deadlock and falsely stall reconciliation.
            // Keep durable obligations for a later authoritative retry.
            throw new IllegalStateException("Database write failed while closing trade", e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** Bind the fast-band exit to this exact open lot. An older trade cannot delay protection. */
    public boolean fastEtfEntry(String broker,String symbol,Instant entered,double price,double quantity) {
        if (entered==null) return false;
        String sql="""
            SELECT entry_reason,entry_etf_band,entry_fill_pending FROM trades WHERE broker=? AND symbol=? AND status='OPEN'
            AND entry_time=? AND entry_price=? AND quantity=? AND entry_client_order_id IS NOT NULL
            """;
        long stamp=lock.readLock();
        try (var ps=connection.prepareStatement(sql)) {
            ps.setString(1,broker);
            ps.setString(2,symbol);
            ps.setString(3,entered.toString());
            ps.setDouble(4,price);
            ps.setDouble(5,quantity);
            try (var rows=ps.executeQuery()) {
                if (!rows.next() || rows.getBoolean(3)) return false;
                String band = rows.getString(2);
                boolean fast = band == null
                        ? java.util.Objects.toString(rows.getString(1),"").endsWith(" etf24=FAST")
                        : "FAST".equals(band);
                return fast && !rows.next();
            }
        } catch (SQLException e) {
            return false;
        } finally { lock.unlockRead(stamp); }
    }

    /** Update entry_reason on the most recent OPEN trade (called immediately after recordTrade). */
    public void setEntryReason(String symbol, String broker, String reason) {
        String sql = "UPDATE trades SET entry_reason = ? " +
                     "WHERE id = (SELECT id FROM trades WHERE symbol = ? AND broker = ? " +
                     "            AND status = 'OPEN' ORDER BY entry_time DESC LIMIT 1)";
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, reason);
            ps.setString(2, symbol);
            ps.setString(3, broker);
            ps.executeUpdate();
        } catch (SQLException e) {
            logger.warn("setEntryReason failed for {}: {}", symbol, e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    // ── blocked_entries ──────────────────────────────────────────────────────

    /** Persist a blocked entry decision for post-session analysis. Non-fatal — never throws. */
    public void saveBlockedEntry(String symbol, String profile, String reason,
                                 double price, String regime, double vix) {
        String sql = "INSERT INTO blocked_entries (symbol, profile, reason, price, regime, vix) " +
                     "VALUES (?, ?, ?, ?, ?, ?)";
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, symbol);
            ps.setString(2, profile);
            ps.setString(3, reason);
            ps.setDouble(4, price);
            ps.setString(5, regime);
            ps.setDouble(6, vix);
            ps.executeUpdate();
        } catch (SQLException e) {
            logger.warn("saveBlockedEntry failed for {}: {}", symbol, e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    // ── daily_summary ────────────────────────────────────────────────────────

    /** Upsert today's trading summary. Called once at EOD cleanup completion. */
    public void saveDailySummary(String date, int trades, int wins, int losses,
                                 double netPnl, String regime, double vixOpen, int blockedCount) {
        String sql = """
            INSERT INTO daily_summary (date, trades, wins, losses, net_pnl, regime, vix_open, blocked_count)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(date) DO UPDATE SET
                trades = excluded.trades, wins = excluded.wins, losses = excluded.losses,
                net_pnl = excluded.net_pnl, regime = excluded.regime,
                vix_open = excluded.vix_open, blocked_count = excluded.blocked_count
            """;
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, date);
            ps.setInt(2, trades);
            ps.setInt(3, wins);
            ps.setInt(4, losses);
            ps.setDouble(5, netPnl);
            ps.setString(6, regime);
            ps.setDouble(7, vixOpen);
            ps.setInt(8, blockedCount);
            ps.executeUpdate();
            logger.info("[DAILY_SUMMARY] {} trades={} wins={} losses={} pnl=${} regime={} blocked={}",
                date, trades, wins, losses, String.format("%.2f", netPnl), regime, blockedCount);
        } catch (SQLException e) {
            logger.warn("saveDailySummary failed: {}", e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** Count today's closed trades (wins and losses separately). Returns int[]{total, wins, losses}. */
    public int[] getTodayTradeCounts() {
        String sql = "SELECT COUNT(*) as total, " +
                     "SUM(CASE WHEN pnl > 0 THEN 1 ELSE 0 END) as wins, " +
                     "SUM(CASE WHEN pnl <= 0 THEN 1 ELSE 0 END) as losses " +
                     "FROM active_trades WHERE status = 'CLOSED' AND DATE(exit_time) = DATE('now')";
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement(sql);
             var rs = ps.executeQuery()) {
            if (rs.next()) {
                return new int[]{rs.getInt("total"), rs.getInt("wins"), rs.getInt("losses")};
            }
        } catch (SQLException e) {
            logger.warn("getTodayTradeCounts failed: {}", e.getMessage());
        } finally {
            lock.unlockRead(stamp);
        }
        return new int[]{0, 0, 0};
    }

    /** Count today's blocked entries. */
    public int getTodayBlockedCount() {
        String sql = "SELECT COUNT(*) as cnt FROM blocked_entries WHERE DATE(ts) = DATE('now')";
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement(sql);
             var rs = ps.executeQuery()) {
            if (rs.next()) return rs.getInt("cnt");
        } catch (SQLException e) {
            logger.warn("getTodayBlockedCount failed: {}", e.getMessage());
        } finally {
            lock.unlockRead(stamp);
        }
        return 0;
    }

    /**
     * Recent blocked entries (newest first) for post-session diagnosis — "what did the bot NOT
     * trade today and why?". ts is stored by SQLite datetime('now'), i.e. UTC.
     */
    public java.util.List<java.util.Map<String, Object>> getBlockedEntries(int days, int limit) {
        String sql = "SELECT ts, symbol, profile, reason, price, regime, vix FROM blocked_entries " +
                     "WHERE ts >= datetime('now', ?) ORDER BY id DESC LIMIT ?";
        var out = new java.util.ArrayList<java.util.Map<String, Object>>();
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, "-" + Math.max(1, days) + " days");
            ps.setInt(2, Math.max(1, Math.min(limit, 5000)));
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var row = new java.util.LinkedHashMap<String, Object>();
                    row.put("ts", rs.getString("ts"));
                    row.put("symbol", rs.getString("symbol"));
                    row.put("profile", rs.getString("profile"));
                    row.put("reason", rs.getString("reason"));
                    row.put("price", rs.getDouble("price"));
                    row.put("regime", rs.getString("regime"));
                    row.put("vix", rs.getDouble("vix"));
                    out.add(row);
                }
            }
        } catch (SQLException e) {
            logger.warn("getBlockedEntries failed: {}", e.getMessage());
        } finally {
            lock.unlockRead(stamp);
        }
        return out;
    }

    // ── system_events ────────────────────────────────────────────────────────

    /** Persist a system-level event (heartbeat pause/resume, etc.) for post-session diagnosis. Non-fatal — never throws. */
    public void saveSystemEvent(String category, String detail) {
        String sql = "INSERT INTO system_events (category, detail) VALUES (?, ?)";
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, category);
            ps.setString(2, detail);
            ps.executeUpdate();
        } catch (SQLException e) {
            logger.warn("saveSystemEvent failed for {}: {}", category, e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** Recent system events (newest first) -- "what happened to the bot's own health today?". */
    public java.util.List<java.util.Map<String, Object>> getSystemEvents(int days, int limit) {
        String sql = "SELECT ts, category, detail FROM system_events " +
                     "WHERE ts >= datetime('now', ?) ORDER BY id DESC LIMIT ?";
        var out = new java.util.ArrayList<java.util.Map<String, Object>>();
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, "-" + Math.max(1, days) + " days");
            ps.setInt(2, Math.max(1, Math.min(limit, 5000)));
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var row = new java.util.LinkedHashMap<String, Object>();
                    row.put("ts", rs.getString("ts"));
                    row.put("category", rs.getString("category"));
                    row.put("detail", rs.getString("detail"));
                    out.add(row);
                }
            }
        } catch (SQLException e) {
            logger.warn("getSystemEvents failed: {}", e.getMessage());
        } finally {
            lock.unlockRead(stamp);
        }
        return out;
    }

    // ── fill reconciliation / rolling symbol stats ───────────────────────────

    /** A closed trade row, as needed by the daily fill reconciler and digest. */
    public record TradeRow(int id, String symbol, String strategy, Instant entryTime, Instant exitTime,
                           double entryPrice, double exitPrice, double quantity, double pnl,
                           String exitReason, String entryReason, String entryRegime) {
        public TradeRow(int id, String symbol, String strategy, Instant entryTime, Instant exitTime,
                        double entryPrice, double exitPrice, double quantity, double pnl,
                        String exitReason, String entryReason) {
            this(id,symbol,strategy,entryTime,exitTime,entryPrice,exitPrice,quantity,pnl,exitReason,entryReason,null);
        }
    }

    /** Closed trades of {@code broker} whose exit_time falls in [from, to). Never return a partial ledger. */
    public java.util.List<TradeRow> getClosedTradesBetween(String broker, Instant from, Instant to) {
        // exit_time is Instant.toString() (variable fractional digits), so narrow by date prefix in SQL
        // and do the exact comparison in Java rather than trusting string order at second boundaries.
        String sql = "SELECT id, symbol, strategy, entry_time, exit_time, entry_price, exit_price, quantity, pnl, " +
                     "exit_reason, entry_reason, regime FROM trades WHERE broker = ? AND status = 'CLOSED' " +
                     "AND exit_time >= ? AND exit_time < ? ORDER BY exit_time, id";
        var out = new java.util.ArrayList<TradeRow>();
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, broker);
            ps.setString(2, from.toString().substring(0, 10));
            ps.setString(3, to.plus(java.time.Duration.ofDays(1)).toString().substring(0, 10));
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    Instant exit = Instant.parse(rs.getString("exit_time"));
                    if (exit.isBefore(from) || !exit.isBefore(to)) continue;
                    double pnl = rs.getDouble("pnl");
                    if (rs.wasNull() || !Double.isFinite(pnl)) {
                        throw new IllegalStateException("Invalid P&L for closed trade " + rs.getInt("id"));
                    }
                    out.add(new TradeRow(rs.getInt("id"), rs.getString("symbol"), rs.getString("strategy"),
                        Instant.parse(rs.getString("entry_time")), exit,
                        rs.getDouble("entry_price"), rs.getDouble("exit_price"), rs.getDouble("quantity"),
                        pnl, rs.getString("exit_reason"), rs.getString("entry_reason"), rs.getString("regime")));
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read complete closed trade ledger", e);
        } finally {
            lock.unlockRead(stamp);
        }
        return out;
    }

    /** Overwrite a closed trade's prices/P&L with broker-fill-based values (see FillReconciler). */
    public void updateTradeFills(int id, double entryPrice, double exitPrice, double pnl) {
        String sql = "UPDATE trades SET entry_price = ?, exit_price = ?, pnl = ? WHERE id = ? AND status = 'CLOSED'";
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setDouble(1, entryPrice);
            ps.setDouble(2, exitPrice);
            ps.setDouble(3, pnl);
            ps.setInt(4, id);
            if (ps.executeUpdate() != 1) throw new IllegalStateException("Missing closed trade " + id);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot update fills for trade " + id, e);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** Trailing per-symbol(+regime) performance over a window — feeds the rolling-expectancy entry gate. */
    public record SymbolWindowStats(int trades, double winRate, double avgReturnPct, double netPnl) {}

    /**
     * Last {@code limit} closed trades of {@code symbol} in {@code regime} (null = any regime) that closed
     * within {@code sinceDays}. Old trades age out of the window, so a symbol the gate blocked recovers by
     * itself instead of being banned forever. 'recovered' rows are bookkeeping duplicates, not signals.
     * Returns null when there are no trades in the window.
     */
    public SymbolWindowStats getRecentSymbolStats(String symbol, String regime, int sinceDays, int limit) {
        String sql = "SELECT pnl, entry_price, quantity FROM active_trades WHERE symbol = ? AND status = 'CLOSED' " +
                     "AND COALESCE(strategy, '') != 'recovered' AND exit_time >= ? " +
                     (regime != null ? "AND regime = ? " : "") + "ORDER BY exit_time DESC LIMIT ?";
        long stamp = lock.readLock();
        try (var ps = connection.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, symbol);
            ps.setString(i++, Instant.now().minus(java.time.Duration.ofDays(Math.max(1, sinceDays))).toString());
            if (regime != null) ps.setString(i++, regime);
            ps.setInt(i, Math.max(1, limit));
            int n = 0, wins = 0;
            double retSum = 0, net = 0;
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    double pnl = rs.getDouble("pnl");
                    double notional = rs.getDouble("entry_price") * rs.getDouble("quantity");
                    n++;
                    if (pnl > 0) wins++;
                    net += pnl;
                    if (notional > 0) retSum += pnl / notional * 100.0;
                }
            }
            if (n == 0) return null;
            return new SymbolWindowStats(n, (double) wins / n, retSum / n, net);
        } catch (SQLException e) {
            logger.warn("getRecentSymbolStats failed for {}: {}", symbol, e.getMessage());
            return null;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    // ── regime_log ───────────────────────────────────────────────────────────

    /** Record a regime change. Non-fatal — never throws. */
    public void saveRegimeLog(String regime, double confidence, double breadth,
                              String trend, String volumeProfile) {
        String sql = "INSERT INTO regime_log (regime, confidence, breadth, trend, volume_profile) " +
                     "VALUES (?, ?, ?, ?, ?)";
        long stamp = lock.writeLock();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, regime);
            ps.setDouble(2, confidence);
            ps.setDouble(3, breadth);
            ps.setString(4, trend);
            ps.setString(5, volumeProfile);
            ps.executeUpdate();
        } catch (SQLException e) {
            logger.warn("saveRegimeLog failed: {}", e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    // ── TTL pruning ──────────────────────────────────────────────────────────

    /** Remove stale observability data on startup. Called once from createTables(). */
    private void pruneOldObservabilityData() {
        long stamp = lock.writeLock();
        try (var stmt = connection.createStatement()) {
            int blockedDeleted = stmt.executeUpdate(
                "DELETE FROM blocked_entries WHERE ts < datetime('now', '-30 days')");
            int regimeDeleted = stmt.executeUpdate(
                "DELETE FROM regime_log WHERE ts < datetime('now', '-60 days')");
            int systemEventsDeleted = stmt.executeUpdate(
                "DELETE FROM system_events WHERE ts < datetime('now', '-30 days')");
            if (blockedDeleted > 0 || regimeDeleted > 0 || systemEventsDeleted > 0) {
                logger.info("Pruned {} blocked_entries, {} regime_log, {} system_events rows older than TTL",
                    blockedDeleted, regimeDeleted, systemEventsDeleted);
            }
        } catch (SQLException e) {
            logger.warn("pruneOldObservabilityData failed (non-fatal): {}", e.getMessage());
        } finally {
            lock.unlockWrite(stamp);
        }
    }
}


