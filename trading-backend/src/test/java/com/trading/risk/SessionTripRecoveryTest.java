package com.trading.risk;

import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class SessionTripRecoveryTest {
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T17:00:00Z"), ZoneOffset.UTC);

    @Test void newProcessRestoresCommittedTripOnlyForMatchingAccountAndDate(@TempDir Path dir) {
        String path = dir.resolve("risk.db").toString();
        try (var db = new TradeDatabase(path)) {
            var original = new CircuitBreakerState(1, 0.03, clock);
            original.rolloverIfNewDay(1000);
            original.recordTrade(-2);
            original.syncSessionTrip(db, "ALPACA", "account-a");
        }
        try (var db = new TradeDatabase(path)) {
            var restored = new CircuitBreakerState(1, 0.03, clock);
            restored.rolloverIfNewDay(999);
            restored.syncSessionTrip(db, "alpaca", "account-a");
            assertEquals(CircuitBreakerState.TripReason.CONSECUTIVE_LOSSES, restored.tripReason());
            assertTrue(restored.shouldHaltEntries());
            var other = new CircuitBreakerState(1, 0.03, clock);
            other.rolloverIfNewDay(999);
            other.syncSessionTrip(db, "alpaca", "account-b");
            assertFalse(other.shouldHaltEntries());
            var tomorrow = new CircuitBreakerState(1, 0.03, Clock.offset(clock, java.time.Duration.ofDays(1)));
            tomorrow.rolloverIfNewDay(999);
            tomorrow.syncSessionTrip(db, "alpaca", "account-a");
            assertFalse(tomorrow.shouldHaltEntries());
        }
    }

    @Test void unavailableStorageAndMissingAccountCannotAuthorizeEntries(@TempDir Path dir) {
        var breaker = new CircuitBreakerState(1, 0.03, clock);
        var db = new TradeDatabase(dir.resolve("risk.db").toString());
        try (db) {
            assertThrows(IllegalArgumentException.class, () -> breaker.syncSessionTrip(db, "alpaca", ""));
        }
        assertThrows(IllegalStateException.class, () -> breaker.syncSessionTrip(db, "alpaca", "account-a"));
    }
}
