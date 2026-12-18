package com.trading.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class GenericSellIdentityTest {
    private static void lot(TradeDatabase db, String broker, String symbol, double quantity) {
        db.recordTrade(symbol, "buy", "MAIN", broker, Instant.EPOCH, 100, quantity, 99, 102);
    }

    private static void aliasIntent(Path file, String broker, String symbol) throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             var stmt = conn.prepareStatement("""
                     INSERT INTO broker_exit_intents
                         (broker,symbol,client_order_id,quantity,state)
                     VALUES (?,?, 'alias-intent', 2, 'SUBMITTING')
                     """)) {
            stmt.setString(1, broker);
            stmt.setString(2, symbol);
            assertEquals(1, stmt.executeUpdate());
        }
    }

    private static void protectedAmendment(Path file, long lotId) throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             var stmt = conn.prepareStatement("""
                     INSERT INTO protected_exit_amendments
                         (lot_id,parent_id,take_profit_id,stop_id,client_id,target_price)
                     VALUES (?, 'parent','tp','stop','amendment','101')
                     """)) {
            stmt.setLong(1, lotId);
            assertEquals(1, stmt.executeUpdate());
        }
    }

    @Test void caseAliasJournalBlocksGenericClaim(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("journal.db");
        try (var db = new TradeDatabase(file.toString())) {
            lot(db, "alpaca", "SPY", 2);
            aliasIntent(file, "ALPACA", "spy");

            assertTrue(db.hasAmbiguousBrokerExitIntentIdentity("alpaca", "SPY"));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "generic", 2));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            assertEquals("SUBMITTING", db.getBrokerExitIntent("ALPACA", "spy").state());
        }
    }

    @Test void differentlyCasedOrUnknownOpenLotsBlockGenericClaim(@TempDir Path dir) {
        String[][] aliases = {
                {"ALPACA", "SPY"}, {"alpaca", "spy"}, {"ALPACA", "spy"},
                {" alpaca ", "SPY"}, {null, "SPY"}, {"", "SPY"}
        };
        for (int i=0; i<aliases.length; i++) {
            try (var db = new TradeDatabase(dir.resolve("lot-"+i+".db").toString())) {
                lot(db, "alpaca", "SPY", 2);
                lot(db, aliases[i][0], aliases[i][1], 2);
                assertTrue(db.hasAmbiguousBrokerExitIntentIdentity("alpaca", "SPY"));
                assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "generic", 2));
                assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            }
        }
    }

    @Test void activeProtectedAmendmentOnCaseAliasLotBlocksGenericClaim(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("amendment.db");
        try (var db = new TradeDatabase(file.toString())) {
            lot(db, "alpaca", "SPY", 2);
            lot(db, "ALPACA", "spy", 2);
            long aliasLot;
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
                 var stmt = conn.createStatement();
                 var rows = stmt.executeQuery("SELECT id FROM trades WHERE broker='ALPACA' AND symbol='spy'")) {
                assertTrue(rows.next());
                aliasLot = rows.getLong(1);
            }
            protectedAmendment(file, aliasLot);

            assertTrue(db.hasAmbiguousBrokerExitIntentIdentity("alpaca", "SPY"));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "generic", 2));
            assertNotNull(db.getExitAmendment(aliasLot));
        }
    }

    @Test void existingExactIntentCannotBeConsumedAfterAliasAppears(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("consume.db");
        try (var db = new TradeDatabase(file.toString())) {
            lot(db, "alpaca", "SPY", 2);
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "generic", 2));
            assertFalse(db.hasAmbiguousBrokerExitIntentIdentity("alpaca", "SPY"));
            aliasIntent(file, "alpaca", "spy");

            assertTrue(db.hasAmbiguousBrokerExitIntentIdentity("alpaca", "SPY"));
            assertFalse(db.consumeBrokerExitFill("alpaca", "SPY", "generic"));
            assertEquals("SUBMITTING", db.getBrokerExitIntent("alpaca", "SPY").state());
            assertEquals("SUBMITTING", db.getBrokerExitIntent("alpaca", "spy").state());
        }
    }

    @Test void malformedRequestedIdentityCannotClaimOrConsumeEvenExactMalformedRows(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("padded-request.db");
        try (var db = new TradeDatabase(file.toString())) {
            lot(db, "alpaca", "SPY", 2);
            lot(db, " alpaca ", "SPY", 2);
            assertTrue(db.hasAmbiguousBrokerExitIntentIdentity(" alpaca ", "SPY"));
            assertFalse(db.claimBrokerExitIntent(" alpaca ", "SPY", "generic", 2));
            aliasIntent(file, " alpaca ", "SPY");
            assertFalse(db.consumeBrokerExitFill(" alpaca ", "SPY", "alias-intent"));
            assertEquals("SUBMITTING", db.getBrokerExitIntent(" alpaca ", "SPY").state());
            assertTrue(db.hasAmbiguousBrokerExitIntentIdentity("alpaca", "SPY\t"));
            assertTrue(db.hasAmbiguousBrokerExitIntentIdentity(null, "SPY"));
            assertTrue(db.hasAmbiguousBrokerExitIntentIdentity("alpaca", ""));
        }
    }

    @Test void multipleCanonicalLotsAndUnrelatedOwnersRetainGenericBehavior(@TempDir Path dir) {
        try (var db = new TradeDatabase(dir.resolve("valid.db").toString())) {
            lot(db, "alpaca", "SPY", 2);
            lot(db, "alpaca", "SPY", 1);
            lot(db, "other", "SPY", 2);
            lot(db, "alpaca", "ABC", 2);

            assertFalse(db.hasAmbiguousBrokerExitIntentIdentity("alpaca", "SPY"));
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "generic", 3));
            assertFalse(db.hasAmbiguousBrokerExitIntentIdentity("alpaca", "SPY"));
            assertTrue(db.consumeBrokerExitFill("alpaca", "SPY", "generic"));
            assertEquals("CONSUMED", db.getBrokerExitIntent("alpaca", "SPY").state());
        }
    }
}
