package com.trading.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class AtomicRecoveredEntryTest {
    private final Instant at=Instant.parse("2026-12-24T15:30:00Z");

    private void failAck(String path) throws Exception {
        try(var conn=DriverManager.getConnection("jdbc:sqlite:"+path); var sql=conn.createStatement()) {
            sql.execute("""
                    CREATE TRIGGER fixture_fail_ack BEFORE UPDATE OF state ON broker_entry_intents
                    WHEN NEW.state='ACKNOWLEDGED' BEGIN SELECT RAISE(ABORT,'fixture acknowledgement failure'); END
                    """);
        }
    }
    private void restoreAck(String path) throws Exception {
        try(var conn=DriverManager.getConnection("jdbc:sqlite:"+path); var sql=conn.createStatement()) {
            sql.execute("DROP TRIGGER fixture_fail_ack");
        }
    }

    @Test void failedAckRollsBackInitialLotAndSubsequentRecoveryIsAtomic(@TempDir Path dir) throws Exception {
        String path=dir.resolve("initial.db").toString();
        try(var db=new TradeDatabase(path)) {
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY","entry",3,99,102,"FAST"));
            var intent=db.getBrokerEntryIntent("alpaca","SPY");
            failAck(path);
            var full=new TradeDatabase.RecoveredEntryFill("parent",3,100,at,true);
            assertThrows(IllegalStateException.class,()->db.reconcileRecoveredEntry(intent,null,"MAIN",full));
            assertTrue(db.openReconciliationLots("alpaca").isEmpty());
            assertEquals("SUBMITTING",db.getBrokerEntryIntent("alpaca","SPY").state());
            restoreAck(path);
            assertTrue(db.reconcileRecoveredEntry(intent,null,"MAIN",full));
            assertEquals("ACKNOWLEDGED",db.getBrokerEntryIntent("alpaca","SPY").state());
        }
        try(var reopened=new TradeDatabase(path)) {
            var lot=reopened.openReconciliationLots("alpaca").getFirst();
            assertFalse(lot.entryFillPending());
            assertEquals("entry",lot.entryClientId());
            assertEquals("ACKNOWLEDGED",reopened.getBrokerEntryIntent("alpaca","SPY").state());
        }
    }

    @Test void failedAckRollsBackCumulativeAdvanceAndFinalization(@TempDir Path dir) throws Exception {
        String path=dir.resolve("advance.db").toString();
        try(var db=new TradeDatabase(path)) {
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY","entry",3,99,102,"FAST"));
            var initial=db.getBrokerEntryIntent("alpaca","SPY");
            assertTrue(db.reconcileRecoveredEntry(initial,null,"MAIN",
                    new TradeDatabase.RecoveredEntryFill("parent",1,100,at,false)));
            var intent=db.getBrokerEntryIntent("alpaca","SPY");
            assertEquals("ACKNOWLEDGED",intent.state());
            var partial=db.openReconciliationLots("alpaca").getFirst();
            assertTrue(partial.entryFillPending());
            failAck(path);
            var terminal=new TradeDatabase.RecoveredEntryFill("parent",2,100.5,at.plusSeconds(10),true);
            assertThrows(IllegalStateException.class,()->db.reconcileRecoveredEntry(intent,partial,"MAIN",terminal));
            assertEquals(partial,db.openReconciliationLots("alpaca").getFirst());
            restoreAck(path);
            assertTrue(db.reconcileRecoveredEntry(intent,partial,"MAIN",terminal));
            var closedEntry=db.openReconciliationLots("alpaca").getFirst();
            assertEquals(partial.id(),closedEntry.id());
            assertEquals(2,closedEntry.quantity());
            assertFalse(closedEntry.entryFillPending());
            assertEquals("ACKNOWLEDGED",db.getBrokerEntryIntent("alpaca","SPY").state());
            assertTrue(db.fastEtfEntry("alpaca","SPY",closedEntry.entryTime(),100.5,2));
            assertFalse(db.reconcileRecoveredEntry(intent,partial,"MAIN",terminal),"stale CAS refuses replay");
            assertEquals(1,db.openReconciliationLots("alpaca").size());
        }
    }
}
