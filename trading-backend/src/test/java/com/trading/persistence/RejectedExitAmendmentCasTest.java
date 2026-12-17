package com.trading.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class RejectedExitAmendmentCasTest {
    @TempDir Path dir;

    @Test void failedReasonedCloseCannotDeadlockOrDiscardOpenLot() throws Exception {
        Path file = dir.resolve("close-failure.db");
        try (var db = new TradeDatabase(file.toString())) {
            db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(30),
                    100, 2, 99, 102, "UNKNOWN", 10, 50, "entry");
            try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
                 var stmt = conn.createStatement()) {
                stmt.execute("CREATE TRIGGER fail_close BEFORE UPDATE OF status ON trades "
                        + "WHEN NEW.status='CLOSED' BEGIN SELECT RAISE(ABORT,'test close failure'); END");
            }
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () ->
                    assertThrows(IllegalStateException.class, () ->
                            db.closeTrade("SPY", Instant.now(), 101, 2, "alpaca", "eod_cleanup")));
            assertEquals(1, db.openReconciliationLots("alpaca").size());
        }
    }

    @Test void rejectedRetryRetainsExclusiveClaimAndRequiresUrgentIncident() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(30),
                    100, 2, 99, 102, "UNKNOWN", 10, 50, "entry");
            var lot = db.openReconciliationLots("alpaca").getFirst();
            var old = new TradeDatabase.ExitAmendment(lot.id(), "parent", "tp", "stop", "old-client",
                    null, "101", "tp");
            var next = new TradeDatabase.ExitAmendment(lot.id(), "parent", "tp", "stop", "next-client",
                    null, "100", "tp");
            assertTrue(db.claimProtectedExitForLot(old, lot, "alpaca", false));
            assertFalse(db.advanceRejectedExitAmendment(old, next, lot, "alpaca", "SPY"));
            assertEquals(old, db.getExitAmendment(lot.id()));
            db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "urgent");
            assertTrue(db.advanceRejectedExitAmendment(old, next, lot, "alpaca", "SPY"));
            assertFalse(db.advanceRejectedExitAmendment(old, next, lot, "alpaca", "SPY"));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "parallel", 2));
            assertEquals(next, db.getExitAmendment(lot.id()));
            // This is the storage portion of typed local no-send recovery;
            // caller proof is exercised at its protected amendment gateway.
            assertTrue(db.restoreKnownUnsubmittedAmendment(next, old, lot, "alpaca", "SPY"));
            assertEquals(old, db.getExitAmendment(lot.id()));
            assertFalse(db.restoreKnownUnsubmittedAmendment(next, old, lot, "alpaca", "SPY"));
            assertFalse(db.unresolvedUrgentExits("alpaca").isEmpty());
        }
    }
}
