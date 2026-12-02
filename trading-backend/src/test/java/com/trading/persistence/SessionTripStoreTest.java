package com.trading.persistence;

import com.trading.risk.CircuitBreakerState.TripReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class SessionTripStoreTest {
    @TempDir Path directory;

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final SessionTripStore.Session SESSION =
            new SessionTripStore.Session("alpaca", "test-account", DAY);
    private static final SessionTripStore.Trip FIRST = new SessionTripStore.Trip(
            TripReason.SESSION_DRAWDOWN, Instant.parse("2026-12-01T15:20:00Z"));

    @Test
    void restartAndRetryPreserveTheFirstCommittedTripForOnlyThatAccountAndDate() throws Exception {
        String url = "jdbc:sqlite:" + directory.resolve("test.db");
        try (var db = DriverManager.getConnection(url)) {
            SessionTripStore.initialize(db);
            SessionTripStore.latch(db, SESSION, FIRST);
        }
        try (var db = DriverManager.getConnection(url)) {
            SessionTripStore.initialize(db);
            SessionTripStore.latch(db, SESSION, new SessionTripStore.Trip(
                    TripReason.CONSECUTIVE_LOSSES, FIRST.observedAt().plusSeconds(1)));
            assertEquals(FIRST, SessionTripStore.load(db, SESSION).orElseThrow());
            assertTrue(SessionTripStore.load(db, new SessionTripStore.Session(
                    "alpaca", "second-account", DAY)).isEmpty());
            assertTrue(SessionTripStore.load(db, new SessionTripStore.Session(
                    "other", "test-account", DAY)).isEmpty());
            assertTrue(SessionTripStore.load(db, new SessionTripStore.Session(
                    "alpaca", "test-account", DAY.plusDays(1))).isEmpty());
        }
    }

    @Test
    void storageErrorsRemainDistinctFromAnEmptySessionAndRollbackIsAtomic() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            assertThrows(SQLException.class, () -> SessionTripStore.load(db, SESSION));
            SessionTripStore.initialize(db);
            db.setAutoCommit(false);
            SessionTripStore.latch(db, SESSION, FIRST);
            assertEquals(FIRST, SessionTripStore.load(db, SESSION).orElseThrow());
            db.rollback();
            assertTrue(SessionTripStore.load(db, SESSION).isEmpty());
        }
    }
}
