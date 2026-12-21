package com.trading.risk;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("CircuitBreakerState Tests (Tier 3.10)")
class CircuitBreakerStateTest {
    public static void main(String[] args) throws Exception {
        var db = new com.trading.persistence.TradeDatabase(args[0]);
        var owner = new CircuitBreakerStateTest().premarket();
        owner.observeLiveSession(db, "acct", 1000, true);
        owner.observeLiveSession(db, "acct", 980, true);
        owner.recordTrade(-1);
        owner.recordTrade(-1);
        java.nio.file.Files.createFile(java.nio.file.Path.of(args[1]));
        Thread.sleep(60000);
    }

    @Test void crashReleasesReservationAndPreservesRisk(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var file = dir.resolve("crash.db").toString();
        var ready = dir.resolve("ready");
        var child = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                getClass().getName(), file, ready.toString()).inheritIO().start();
        try {
            for (int i=0; i<300 && child.isAlive() && !java.nio.file.Files.exists(ready); i++) Thread.sleep(50);
            assertTrue(java.nio.file.Files.exists(ready));
            try (var other = new com.trading.persistence.TradeDatabase(file)) {
                var contender = midday();
                contender.observeLiveSession(other, "acct", 1000, true);
                assertTrue(contender.shouldHaltEntries());
                assertTrue(child.isAlive());
            }
        } finally {
            child.destroyForcibly();
            assertTrue(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
        }
        try (var db = new com.trading.persistence.TradeDatabase(file)) {
            var successor = midday();
            successor.observeLiveSession(db, "acct", 1000, true);
            assertFalse(successor.shouldHaltEntries());
            assertEquals(2, successor.getConsecutiveLosses());
            var state = db.loadOwnedCheckpoint("alpaca","acct",java.time.LocalDate.parse("2026-12-03")).orElseThrow().state();
            assertEquals(980.0, state.low());
            successor.recordTrade(-1);
            assertTrue(successor.shouldHaltEntries());
        }
    }

    @Test void openingTransitionAndVerifiedIdleRecovery() {
        var day = java.time.LocalDate.parse("2026-12-03");
        try (var db = new com.trading.persistence.TradeDatabase(":memory:")) {
            var early = premarket();
            early.observeLiveSession(db, "acct", 1000, true);
            assertFalse(early.shouldHaltEntries());
            assertTrue(db.loadOwnedCheckpoint("alpaca", "acct", day).isPresent());
            early.observeLiveSession(db, "acct", 900, true);
            assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, early.tripReason());
            assertFalse(early.bindVerifiedIdleSession(db, "acct", day, 900));
        }
        try (var db = new com.trading.persistence.TradeDatabase(":memory:")) {
            var late = midday();
            late.observeLiveSession(db, "acct", 1000, true);
            assertEquals(CircuitBreakerState.TripReason.SESSION_HISTORY_UNVERIFIED, late.tripReason());
            assertTrue(late.needsIdleProof());
            assertFalse(late.bindVerifiedIdleSession(db, "other", day, 1000));
            assertFalse(late.bindVerifiedIdleSession(db, "acct", day.plusDays(1), 1000));
            assertFalse(late.bindVerifiedIdleSession(db, "acct", day, 1100));
            assertTrue(late.shouldHaltEntries());
            assertTrue(late.bindVerifiedIdleSession(db, "acct", day, 1000));
            assertFalse(late.shouldHaltEntries());
            assertFalse(late.bindVerifiedIdleSession(db, "acct", day, 1000));
            late.recordTrade(-1);
            assertEquals(1, db.loadOwnedCheckpoint("alpaca", "acct", day).orElseThrow().state().losses());
        }
    }

    @Test void lateProofCannotEraseAnInterveningTripOrCheckpoint() {
        var day = java.time.LocalDate.parse("2026-12-03");
        for (boolean trip : new boolean[]{false, true}) {
            try (var db = new com.trading.persistence.TradeDatabase(":memory:")) {
                var late = midday();
                late.observeLiveSession(db, "acct", 1000, true);
                if (trip) db.syncSessionTrip("alpaca", "acct", day, CircuitBreakerState.TripReason.CONSECUTIVE_LOSSES);
                else db.saveRiskCheckpoint("alpaca", "acct", day, "other",
                        new com.trading.persistence.SessionRiskCheckpoint(1000, 990, 2));
                assertFalse(late.bindVerifiedIdleSession(db, "acct", day, 1000));
                assertTrue(late.shouldHaltEntries());
                if (!trip) assertEquals(2, db.loadOwnedCheckpoint("alpaca", "acct", day).orElseThrow().state().losses());
            }
        }
    }

    private CircuitBreakerState premarket() {
        return new CircuitBreakerState(3, 0.05, java.time.Clock.fixed(
                java.time.Instant.parse("2026-12-03T13:00:00Z"), java.time.ZoneOffset.UTC));
    }

    private CircuitBreakerState midday() {
        return new CircuitBreakerState(3, 0.05, java.time.Clock.fixed(
                java.time.Instant.parse("2026-12-03T17:00:00Z"), java.time.ZoneOffset.UTC));
    }

    @Test void hardLinkCannotOpenSecondRiskStore(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        var file = dir.resolve("trades.db");
        var alias = dir.resolve("other.db");
        try (var db = new com.trading.persistence.TradeDatabase(file.toString())) {
            var owner = premarket();
            owner.observeLiveSession(db, "acct", 1000, true);
            java.nio.file.Files.createLink(alias, file);
            var failure = assertThrows(RuntimeException.class, () -> {
                try (var unexpected = new com.trading.persistence.TradeDatabase(alias.toString())) {
                    fail("Opened a multiply linked SQLite database");
                }
            });
            assertTrue(failure.getCause().getMessage().contains("multiple links"));
            java.nio.file.Files.delete(alias);
            owner.recordTrade(-1);
            assertFalse(owner.shouldHaltEntries());
        }
    }

    @Test void fileSymlinkCannotBypassRiskReservation(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        var file = dir.resolve("trades.db");
        var alias = dir.resolve("alias.db");
        try (var db = new com.trading.persistence.TradeDatabase(file.toString())) {
            java.nio.file.Files.createSymbolicLink(alias, file.getFileName());
            var owner = premarket();
            owner.observeLiveSession(db, "acct", 1000, true);
            owner.recordTrade(-1);
            try (var other = new com.trading.persistence.TradeDatabase(alias.toString())) {
                var contender = midday();
                contender.observeLiveSession(other, "acct", 1000, true);
                assertTrue(contender.shouldHaltEntries());
                assertFalse(java.nio.file.Files.exists(dir.resolve("alias.db.risk-lock")));
                owner.recordTrade(-1);
                assertFalse(owner.shouldHaltEntries());
            }
        }
        try (var db = new com.trading.persistence.TradeDatabase(alias.toString())) {
            var successor = midday();
            successor.observeLiveSession(db, "acct", 1000, true);
            assertEquals(2, successor.getConsecutiveLosses());
            assertFalse(successor.shouldHaltEntries());
        }
    }

    @Test void unchangedCheckpointDoesNotAuthorizeTakeover(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        String file = dir.resolve("ownership.db").toString();
        try (var db = new com.trading.persistence.TradeDatabase(file);
             var other = new com.trading.persistence.TradeDatabase(file)) {
            var owner = premarket();
            owner.observeLiveSession(db, "acct", 1000, true);
            owner.recordTrade(-1);
            for (var connection : java.util.List.of(db, other)) {
                var contender = midday();
                contender.observeLiveSession(connection, "acct", 1000, true);
                assertTrue(contender.shouldHaltEntries());
            }
            owner.recordTrade(-1);
            assertFalse(owner.shouldHaltEntries());
        }
        try (var reopened = new com.trading.persistence.TradeDatabase(file)) {
            var successor = midday();
            successor.observeLiveSession(reopened, "acct", 1000, true);
            assertFalse(successor.shouldHaltEntries());
            assertEquals(2, successor.getConsecutiveLosses());
            successor.recordTrade(-1);
            assertTrue(successor.shouldHaltEntries());
        }
    }

    @Test void repeatedRestartPreservesLossesAndTrip(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        for (int i=0; i<=3; i++) {
            try (var db = new com.trading.persistence.TradeDatabase(dir.resolve("restart.db").toString())) {
                var cb = i == 0 ? premarket() : midday();
                cb.observeLiveSession(db, "acct", 1000, true);
                assertEquals(i, cb.getConsecutiveLosses());
                assertEquals(i==3, cb.shouldHaltEntries());
                if (i<3) cb.recordTrade(-1);
            }
        }
    }

    @Test void staleRecoveryCannotClaimChangedCheckpoint(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        String file = dir.resolve("race.db").toString();
        var date = java.time.LocalDate.of(2026, 12, 3);
        try (var contender = new com.trading.persistence.TradeDatabase(file) {
            int attempts;
            @Override public boolean claimRiskCheckpoint(String account, java.time.LocalDate day,
                    OwnedCheckpoint prior, String writer, double low) {
                attempts++;
                assertEquals(0, prior.state().losses());
                return super.claimRiskCheckpoint(account, day, prior, writer, low);
            }
        }) {
            var second = midday();
            com.trading.persistence.TradeDatabase.OwnedCheckpoint changed;
            try (var owner = new com.trading.persistence.TradeDatabase(file)) {
                var first = premarket();
                first.observeLiveSession(owner, "acct", 1000, true);
                second.observeLiveSession(contender, "acct", 1000, false);
                assertTrue(second.shouldHaltEntries());
                assertEquals(0, contender.attempts);
                first.recordTrade(-1);
                changed = owner.loadOwnedCheckpoint("alpaca", "acct", date).orElseThrow();
                assertEquals(1, changed.state().losses());
            }
            // Reservation is free now. Only the stale snapshot must prevent takeover.
            second.observeLiveSession(contender, "acct", 1000, true);
            assertEquals(1, contender.attempts);
            assertTrue(second.shouldHaltEntries());
            second.observeLiveSession(contender, "acct", 1000, true);
            assertTrue(second.shouldHaltEntries());
            assertEquals(1, contender.attempts);
            assertEquals(changed, contender.loadOwnedCheckpoint("alpaca", "acct", date).orElseThrow());
            try (var fresh = new com.trading.persistence.TradeDatabase(file)) {
                var successor = midday();
                successor.observeLiveSession(fresh, "acct", 1000, true);
                assertFalse(successor.shouldHaltEntries());
                assertEquals(1, successor.getConsecutiveLosses());
            }
            assertEquals(changed.state(), contender.loadOwnedCheckpoint("alpaca", "acct", date).orElseThrow().state());
        }
        try (var reopened = new com.trading.persistence.TradeDatabase(file)) {
            var third = midday();
            third.observeLiveSession(reopened, "acct", 1000, true);
            assertEquals(1, third.getConsecutiveLosses());
            assertFalse(third.shouldHaltEntries());
        }
    }

    @Test
    @DisplayName("trips after N consecutive losses")
    void tripsOnConsecutiveLosses() {
        var cb = new CircuitBreakerState(3, 0.05);
        cb.resetForNewSession(10_000);
        cb.recordTrade(-100);
        cb.recordTrade(-100);
        assertFalse(cb.shouldHaltEntries());
        cb.recordTrade(-100);
        assertTrue(cb.shouldHaltEntries());
        assertEquals(CircuitBreakerState.TripReason.CONSECUTIVE_LOSSES, cb.tripReason());
    }

    @Test
    @DisplayName("a winning trade resets the loss streak")
    void winResetsStreak() {
        var cb = new CircuitBreakerState(3, 0.05);
        cb.resetForNewSession(10_000);
        cb.recordTrade(-50);
        cb.recordTrade(-50);
        cb.recordTrade(+100);   // win
        cb.recordTrade(-50);
        cb.recordTrade(-50);
        assertFalse(cb.shouldHaltEntries(), "two losses < 3 should not trip");
    }

    @Test
    @DisplayName("trips on session drawdown")
    void tripsOnDrawdown() {
        var cb = new CircuitBreakerState(10, 0.05); // 5% DD
        cb.resetForNewSession(10_000);
        cb.updateEquity(9_700); // 3% DD
        assertFalse(cb.shouldHaltEntries());
        cb.updateEquity(9_400); // 6% DD
        assertTrue(cb.shouldHaltEntries());
        assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, cb.tripReason());
    }

    @Test
    @DisplayName("breakeven trades leave the streak untouched")
    void breakevenIsNeutral() {
        var cb = new CircuitBreakerState(2, 0.10);
        cb.resetForNewSession(10_000);
        cb.recordTrade(-50);
        cb.recordTrade(0.0);     // breakeven
        cb.recordTrade(-50);
        assertTrue(cb.shouldHaltEntries(), "two losses with breakeven in between should still trip");
    }

    @Test
    @DisplayName("resetForNewSession clears all state")
    void resetClears() {
        var cb = new CircuitBreakerState(2, 0.05);
        cb.resetForNewSession(10_000);
        cb.recordTrade(-100);
        cb.recordTrade(-100);
        assertTrue(cb.shouldHaltEntries());
        cb.resetForNewSession(11_000);
        assertFalse(cb.shouldHaltEntries());
        assertEquals(0, cb.getConsecutiveLosses());
    }

    @Test
    @DisplayName("drawdown pct uses the session start equity baseline")
    void drawdownReadsBaseline() {
        var cb = new CircuitBreakerState(10, 0.10);
        cb.resetForNewSession(10_000);
        cb.updateEquity(9_500);
        assertEquals(0.05, cb.getSessionDrawdownPct(), 1e-9);
    }
}
