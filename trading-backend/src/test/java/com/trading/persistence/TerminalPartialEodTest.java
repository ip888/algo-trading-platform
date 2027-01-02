package com.trading.persistence;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class TerminalPartialEodTest {
    private final Instant at=Instant.parse("2026-12-24T15:30:00Z");

    @Test void onlyClosedVerifiedTerminalPartialCanResolveExistingIntent() {
        try(var db=new TradeDatabase(":memory:")) {
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY","entry",3,99,102,"FAST"));
            var intent=db.getBrokerEntryIntent("alpaca","SPY");
            assertTrue(db.reconcileRecoveredEntry(intent,null,"MAIN",
                    new TradeDatabase.RecoveredEntryFill("parent",2,100,at,true)));
            db.updateBrokerEntryIntent("alpaca","SPY","entry","ACKNOWLEDGED");
            assertTrue(db.hasUnresolvedBrokerIntents("alpaca"),"open lot never proves EOD");
            var lot=db.openReconciliationLots("alpaca").getFirst();
            // This simulates separately verified exit closure, not a broker order.
            assertTrue(db.closeReconciledLot("alpaca",lot,at.plusSeconds(10),101));
            assertFalse(db.hasUnresolvedBrokerIntents("alpaca"));
            assertNotNull(db.getBrokerEntryIntent("alpaca","SPY"),"EOD audit never releases order journal");
        }
    }

    @Test void activePartialStillUnresolvedEvenIfLocalRowMarkedClosed() {
        try(var db=new TradeDatabase(":memory:")) {
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY","entry",3,99,102,"FAST"));
            var intent=db.getBrokerEntryIntent("alpaca","SPY");
            assertTrue(db.reconcileRecoveredEntry(intent,null,"MAIN",
                    new TradeDatabase.RecoveredEntryFill("parent",2,100,at,false)));
            db.updateBrokerEntryIntent("alpaca","SPY","entry","ACKNOWLEDGED");
            var lot=db.openReconciliationLots("alpaca").getFirst();
            assertTrue(db.closeReconciledLot("alpaca",lot,at.plusSeconds(10),101));
            assertTrue(db.hasUnresolvedBrokerIntents("alpaca"),"pending fill evidence cannot be hidden by local close");
        }
    }

    @Test void legacyReducedQuantityOrUnmatchedIdCannotResolve() {
        try(var db=new TradeDatabase(":memory:")) {
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY","entry",3,99,102,"FAST"));
            db.updateBrokerEntryIntent("alpaca","SPY","entry","ACKNOWLEDGED");
            // Matching client identity alone is not verified terminal partial broker identity.
            db.recordTradeWithContext("SPY","legacy","MAIN","alpaca",at,100,2,99,102,"WEAK_BEAR",20,.3,"entry");
            var lot=db.openReconciliationLots("alpaca").getFirst();
            assertTrue(db.closeReconciledLot("alpaca",lot,at.plusSeconds(10),101));
            assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
        }
        try(var db=new TradeDatabase(":memory:")) {
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY","entry",3,99,102,"FAST"));
            db.updateBrokerEntryIntent("alpaca","SPY","entry","ACKNOWLEDGED");
            db.recordTradeWithContext("SPY","legacy","MAIN","alpaca",at,100,3,99,102,"WEAK_BEAR",20,.3,"wrong");
            var lot=db.openReconciliationLots("alpaca").getFirst();
            assertTrue(db.closeReconciledLot("alpaca",lot,at.plusSeconds(10),101));
            assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
        }
    }
}
