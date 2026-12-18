package com.trading.persistence;

import com.trading.risk.CircuitBreakerState.TripReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class BuyEntryIdentityTest {
    private static void lot(TradeDatabase db, String broker, String symbol) {
        db.recordTrade(symbol, "buy", "MAIN", broker, Instant.EPOCH, 100, 2, 99, 102);
    }

    private static void entry(Path file, String broker, String symbol) throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             var stmt = conn.prepareStatement("""
                     INSERT INTO broker_entry_intents (broker,symbol,client_order_id,state)
                     VALUES (?,?, 'prior-entry', 'SUBMITTING')
                     """)) {
            stmt.setString(1, broker);
            stmt.setString(2, symbol);
            assertEquals(1, stmt.executeUpdate());
        }
    }

    private static void exit(Path file, String broker, String symbol, String state) throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             var stmt = conn.prepareStatement("""
                     INSERT INTO broker_exit_intents (broker,symbol,client_order_id,quantity,state)
                     VALUES (?,?, 'prior-exit',2,?)
                     """)) {
            stmt.setString(1, broker);
            stmt.setString(2, symbol);
            stmt.setString(3, state);
            assertEquals(1, stmt.executeUpdate());
        }
    }

    @Test void caseOrWhitespaceEntryAliasVetoesCanonicalAdmission(@TempDir Path dir) throws Exception {
        String[][] aliases = {
                {"alpaca", "SPY"}, {"ALPACA", "SPY"}, {"alpaca", "spy"},
                {" alpaca ", "SPY"}, {"alpaca", "\tSPY\n"}, {"", "SPY"}
        };
        for (int i = 0; i < aliases.length; i++) {
            Path file = dir.resolve("entry-" + i + ".db");
            try (var db = new TradeDatabase(file.toString())) {
                entry(file, aliases[i][0], aliases[i][1]);
                assertFalse(db.claimBrokerEntryIntent("alpaca", "SPY", "new", 2, 99, 102));
                assertEquals("prior-entry", db.getBrokerEntryIntent(aliases[i][0], aliases[i][1]).clientOrderId());
                assertTrue(db.claimBrokerEntryIntent("alpaca", "OTHER", "other", 2, 99, 102));
            }
        }
    }

    @Test void sameSymbolExitJournalVetoesEntryEvenAfterLotIsAbsent(@TempDir Path dir) throws Exception {
        String[][] aliases = {
                {"alpaca", "SPY", "SUBMITTING"}, {"ALPACA", "spy", "CONSUMED"},
                {" alpaca ", "SPY", "SUBMITTING"}, {"alpaca", "\tSPY\n", "CONSUMED"},
                {"", "SPY", "SUBMITTING"}
        };
        for (int i = 0; i < aliases.length; i++) {
            Path file = dir.resolve("exit-" + i + ".db");
            try (var db = new TradeDatabase(file.toString())) {
                exit(file, aliases[i][0], aliases[i][1], aliases[i][2]);
                assertFalse(db.claimBrokerEntryIntent("alpaca", "SPY", "new", 2, 99, 102));
                assertNull(db.getBrokerEntryIntent("alpaca", "SPY"));
                assertEquals(aliases[i][2], db.getBrokerExitIntent(aliases[i][0], aliases[i][1]).state());
                assertTrue(db.claimBrokerEntryIntent("alpaca", "OTHER", "other", 2, 99, 102));
            }
        }
    }

    @Test void existingOpenLotVetoesEntryAtClaimEvenWhenEarlierSnapshotWasFlat(@TempDir Path dir) {
        String[][] aliases = {
                {"alpaca", "SPY"}, {"ALPACA", "SPY"}, {"alpaca", "spy"},
                {"\t ALPACA ", "SPY"}, {"alpaca", " SPY "}, {null, "SPY"}, {"", "SPY"}
        };
        for (int i = 0; i < aliases.length; i++) {
            try (var db = new TradeDatabase(dir.resolve("lot-" + i + ".db").toString())) {
                lot(db, aliases[i][0], aliases[i][1]);
                assertFalse(db.claimBrokerEntryIntent("alpaca", "SPY", "new", 2, 99, 102));
                assertNull(db.getBrokerEntryIntent("alpaca", "SPY"));
                assertTrue(db.claimBrokerEntryIntent("alpaca", "OTHER", "other", 2, 99, 102));
            }
        }
    }

    @Test void malformedRequestCannotClaimAndCanonicalHistoryStillWorks(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("canonical.db");
        try (var db = new TradeDatabase(file.toString())) {
            for (String[] bad : new String[][]{{null, "SPY"}, {"alpaca", null},
                    {"", "SPY"}, {"alpaca", ""}, {" alpaca ", "SPY"}, {"alpaca", "SPY\t"}}) {
                assertFalse(db.claimBrokerEntryIntent(bad[0], bad[1], "bad", 2, 99, 102));
            }
            lot(db, "ALPACA", "spy");
            lot(db, "alpaca", "SPY");
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
                 var stmt = conn.createStatement()) {
                assertEquals(1, stmt.executeUpdate("UPDATE trades SET status='CLOSED' WHERE broker='ALPACA'"));
                assertEquals(1, stmt.executeUpdate("UPDATE trades SET status='CANCELLED' WHERE broker='alpaca'"));
            }
            lot(db, "different", "SPY");
            lot(db, "alpaca", "OTHER");
            entry(file, "different", "SPY");
            exit(file, "different", "SPY", "SUBMITTING");
            assertTrue(db.claimBrokerEntryIntent("alpaca", "SPY", "new", 2, 99, 102));
            assertEquals("new", db.getBrokerEntryIntent("alpaca", "SPY").clientOrderId());
        }
    }

    @Test void preservesSessionTripAndUrgentAccountVetoes(@TempDir Path dir) {
        try (var db = new TradeDatabase(dir.resolve("session.db").toString())) {
            LocalDate day = LocalDate.of(2026, 12, 17);
            assertEquals(TripReason.SESSION_DRAWDOWN,
                    db.syncSessionTrip("alpaca", "acct", day, TripReason.SESSION_DRAWDOWN).orElseThrow());
            assertFalse(db.claimEntryIntentUnlessTripped("ALPACA", "acct", day, "SPY", "risk", 2, 99, 102));
            assertTrue(db.claimEntryIntentUnlessTripped("alpaca", "other", day, "SPY", "other-acct", 2, 99, 102));
            assertTrue(db.claimEntryIntentUnlessTripped("alpaca", "acct", day.plusDays(1), "ABC", "next-day", 2, 99, 102));
            db.rememberUrgentExit(" ALPACA\t", "OTHER", 1, "test");
            assertFalse(db.claimEntryIntentUnlessTripped("alpaca", "other", day, "XYZ", "urgent", 2, 99, 102));
            assertFalse(db.claimBrokerEntryIntent("alpaca", "XYZ", "urgent-v2", 2, 99, 102));
            assertTrue(db.claimEntryIntentUnlessTripped("different", "acct", day, "XYZ", "other-broker", 2, 99, 102));
        }
    }
}
