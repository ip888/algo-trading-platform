package com.trading.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class UnresolvedBrokerIntentLocalLotTest {
    @TempDir Path dir;

    @Test void eodBlocksUnknownLocalStatusAndUnknownBrokerOwnership() throws Exception {
        Path path = dir.resolve("eod-local-status.db");
        try (var db = new TradeDatabase(path.toString())) {
            db.recordTrade("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(30),
                    100, 2, 99, 102);
            assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
            try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
                 var stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE trades SET status='UNKNOWN'");
                assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
                stmt.executeUpdate("UPDATE trades SET broker=NULL");
                assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
                stmt.executeUpdate("UPDATE trades SET broker='ALPACA',status='UNKNOWN'");
                assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
                stmt.executeUpdate("UPDATE trades SET broker='test-broker'");
                assertFalse(db.hasUnresolvedBrokerIntents("alpaca"));
                stmt.executeUpdate("UPDATE trades SET broker='alpaca',status='CANCELLED'");
                assertFalse(db.hasUnresolvedBrokerIntents("alpaca"), "Existing terminal audit status remains supported");
                stmt.executeUpdate("UPDATE trades SET status='CLOSED'");
                assertFalse(db.hasUnresolvedBrokerIntents("alpaca"));
            }
        }
    }

    @Test void eodBlocksAmendmentUnlessItsLotIsKnownClosed() throws Exception {
        Path path = dir.resolve("eod-local-amendment.db");
        try (var db = new TradeDatabase(path.toString())) {
            db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(30),
                    100, 2, 99, 102, "UNKNOWN", 10, 50, "entry");
            var lot = db.openReconciliationLots("alpaca").getFirst();
            var amendment = new TradeDatabase.ExitAmendment(lot.id(), "parent", "tp", "stop", "amendment", null, "101", "tp");
            assertTrue(db.claimProtectedExitForLot(amendment, lot, "alpaca", false));
            try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
                 var stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE trades SET status='CANCELLED'");
                assertTrue(db.hasUnresolvedBrokerIntents("alpaca"), "CANCELLED cannot resolve a protected amendment");
                stmt.executeUpdate("UPDATE trades SET status='UNKNOWN'");
                assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
                stmt.executeUpdate("UPDATE trades SET status='CLOSED'");
                assertFalse(db.hasUnresolvedBrokerIntents("alpaca"));
            }
        }
    }
}
