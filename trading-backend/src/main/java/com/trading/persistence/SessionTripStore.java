package com.trading.persistence;

import com.trading.risk.CircuitBreakerState.TripReason;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;

/** Session-scoped latch. The caller owns the connection, transaction and write lock. */
final class SessionTripStore {
    record Session(String broker, String accountId, LocalDate tradingDate) {
        Session {
            if (broker == null || broker.isBlank() || accountId == null || accountId.isBlank()) {
                throw new IllegalArgumentException("Broker and account are required");
            }
            Objects.requireNonNull(tradingDate);
        }
    }

    record Trip(TripReason reason, Instant observedAt) {
        Trip {
            Objects.requireNonNull(reason);
            Objects.requireNonNull(observedAt);
        }
    }

    private SessionTripStore() {}

    static void initialize(Connection connection) throws SQLException {
        try (var stmt = connection.createStatement()) {
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS session_risk_trips (
                    broker TEXT NOT NULL, account_id TEXT NOT NULL, trading_date TEXT NOT NULL,
                    reason TEXT NOT NULL, observed_at TEXT NOT NULL,
                    PRIMARY KEY (broker, account_id, trading_date)
                )
                """);
        }
    }

    /** First committed trip wins, including across retries and restarts. */
    static void latch(Connection connection, Session session, Trip trip) throws SQLException {
        try (var stmt = connection.prepareStatement("""
                INSERT INTO session_risk_trips (broker, account_id, trading_date, reason, observed_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (broker, account_id, trading_date) DO NOTHING
                """)) {
            stmt.setString(1, session.broker());
            stmt.setString(2, session.accountId());
            stmt.setString(3, session.tradingDate().toString());
            stmt.setString(4, trip.reason().name());
            stmt.setString(5, trip.observedAt().toString());
            stmt.executeUpdate();
        }
    }

    /** Empty means no committed trip for this session. Errors must propagate to recovery. */
    static Optional<Trip> load(Connection connection, Session session) throws SQLException {
        try (var stmt = connection.prepareStatement("""
                SELECT reason, observed_at FROM session_risk_trips
                WHERE broker = ? AND account_id = ? AND trading_date = ?
                """)) {
            stmt.setString(1, session.broker());
            stmt.setString(2, session.accountId());
            stmt.setString(3, session.tradingDate().toString());
            try (var rows = stmt.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                return Optional.of(new Trip(TripReason.valueOf(rows.getString(1)),
                        Instant.parse(rows.getString(2))));
            }
        }
    }
}
