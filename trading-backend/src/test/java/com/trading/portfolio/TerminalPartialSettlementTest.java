package com.trading.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.api.ResilientBrokerClient;
import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TerminalPartialSettlementTest extends ProfileManagerTestBase {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant AT=Instant.parse("2026-12-24T15:30:00Z"), SOLD=AT.plusSeconds(20);

    private static TradeDatabase.BrokerEntryIntent fixture(TradeDatabase db,boolean urgent,boolean finalized) {
        assertTrue(db.claimBrokerEntryIntent("alpaca","SPY","entry",3,99,102,"FAST"));
        var intent=db.getBrokerEntryIntent("alpaca","SPY");
        assertTrue(db.reconcileRecoveredEntry(intent,null,"MAIN",
                new TradeDatabase.RecoveredEntryFill("parent",2,100,AT,finalized)));
        assertTrue(db.claimBrokerExitIntent("alpaca","SPY","sell",2));
        assertTrue(db.consumeBrokerExitFill("alpaca","SPY","sell"));
        var lot=db.openReconciliationLots("alpaca").getFirst();
        assertTrue(db.closeReconciledLot("alpaca",lot,SOLD,101));
        if (urgent) db.rememberUrgentExit("alpaca","SPY",AT.plusSeconds(10).toEpochMilli(),"fixture");
        return db.getBrokerEntryIntent("alpaca","SPY");
    }
    private static ObjectNode buy() {
        return JSON.createObjectNode().put("id","parent").put("client_order_id","entry")
                .put("symbol","SPY").put("side","buy").put("status","canceled")
                .put("qty","3").put("filled_qty","2").put("filled_avg_price","100.00")
                .put("submitted_at",AT.minusSeconds(10).toString()).put("canceled_at",AT.toString());
    }
    private static ObjectNode sell() {
        return JSON.createObjectNode().put("id","exit").put("client_order_id","sell")
                .put("symbol","SPY").put("side","sell").put("status","filled")
                .put("qty","2").put("filled_qty","2").put("filled_avg_price","101")
                .put("filled_at",SOLD.toString());
    }
    private static ResilientBrokerClient client(ObjectNode buy,ObjectNode sell) {
        var c=mock(ResilientBrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(c.getOrderByClientOrderId("entry")).thenReturn(buy);
        when(c.getOrderById("parent")).thenReturn(buy.deepCopy());
        when(c.getOrderByClientOrderId("sell")).thenReturn(sell);
        when(c.getOrderById("exit")).thenReturn(sell.deepCopy());
        when(c.getPositions()).thenReturn(List.of());
        when(c.getOpenOrders("SPY")).thenReturn(JSON.createArrayNode());
        return c;
    }
    @Test void exactCanceledPartialCanSettleWithoutInventedFilledAtAndKeepsSellJournal() {
        for (boolean urgent : new boolean[]{false,true}) {
            try (var db=new TradeDatabase(":memory:")) {
                var entry=fixture(db,urgent,true);
                var incident=urgent?db.unresolvedUrgentExits("alpaca").getFirst():null;
                var c=client(buy(),sell());
                assertTrue(TerminalPartialSettlement.resolve(db,c,entry,incident));
                assertNull(db.getBrokerEntryIntent("alpaca","SPY"));
                assertEquals("CONSUMED",db.getBrokerExitIntent("alpaca","SPY").state());
                assertTrue(db.unresolvedUrgentExits("alpaca").isEmpty());
                assertFalse(db.hasUnresolvedBrokerIntents("alpaca"));
                assertFalse(TerminalPartialSettlement.resolve(db,c,entry,incident),"no repeat release");
                verify(c,never()).getOrderHistory(anyString(),anyInt());
            }
        }
    }
    @Test void negativeBrokerEvidenceRetainsBothJournals() {
        for (String caseName : List.of("active","wrongId","wrongQty","mismatchLookup","sellWrongPrice",
                "sellWrongTime","sellMissingTime","position","orders","unknown","noTerminalTime","replacement")) {
            try (var db=new TradeDatabase(":memory:")) {
                var entry=fixture(db,true,true);
                var incident=db.unresolvedUrgentExits("alpaca").getFirst();
                var b=buy(); var s=sell();
                switch (caseName) {
                    case "active" -> b.put("status","partially_filled");
                    case "wrongId" -> b.put("id","other");
                    case "wrongQty" -> b.put("qty","3.000000000001");
                    case "sellWrongPrice" -> s.put("filled_avg_price","101.01");
                    case "sellWrongTime" -> s.put("filled_at",SOLD.plusSeconds(1).toString());
                    case "sellMissingTime" -> s.remove("filled_at");
                    case "noTerminalTime" -> b.remove("canceled_at");
                    case "replacement" -> b.put("replaced_by","other");
                    default -> {}
                }
                var c=client(b,s);
                switch(caseName) {
                    case "mismatchLookup" -> when(c.getOrderById("parent")).thenReturn(b.deepCopy().put("filled_qty","1"));
                    case "position" -> when(c.getPositions()).thenReturn(List.of(new com.trading.api.model.Position("SPY",1,100,100,0)));
                    case "orders" -> when(c.getOpenOrders("SPY")).thenReturn(JSON.createArrayNode().add("unexpected"));
                    case "unknown" -> when(c.getOpenOrders("SPY")).thenReturn(null);
                    default -> {}
                }
                assertFalse(TerminalPartialSettlement.resolve(db,c,entry,incident),caseName);
                assertEquals(entry,db.getBrokerEntryIntent("alpaca","SPY"),caseName);
                assertEquals(List.of(incident),db.unresolvedUrgentExits("alpaca"),caseName);
            }
        }
    }
    @Test void pendingLotChangedGenerationNoIncidentAndExpiredProofRemainHeld() {
        try (var db=new TradeDatabase(":memory:")) {
            var entry=fixture(db,true,false);
            var incident=db.unresolvedUrgentExits("alpaca").getFirst();
            assertFalse(TerminalPartialSettlement.resolve(db,client(buy(),sell()),entry,incident));
            assertNotNull(db.getBrokerEntryIntent("alpaca","SPY"));
        }
        try (var db=new TradeDatabase(":memory:")) {
            var entry=fixture(db,true,true); var prior=db.unresolvedUrgentExits("alpaca").getFirst();
            db.rememberUrgentExit("alpaca","SPY",AT.plusSeconds(11).toEpochMilli(),"changed");
            assertFalse(TerminalPartialSettlement.resolve(db,client(buy(),sell()),entry,prior));
            assertFalse(TerminalPartialSettlement.resolve(db,client(buy(),sell()),entry,null));
            var current=db.unresolvedUrgentExits("alpaca").getFirst();
            assertFalse(db.resolveTerminalPartialSettlement(entry,current,"parent",
                    db.getBrokerExitIntent("alpaca","SPY"),100,101,SOLD,System.nanoTime()-1));
            assertNotNull(db.getBrokerEntryIntent("alpaca","SPY"));
            assertEquals(List.of(current),db.unresolvedUrgentExits("alpaca"));
        }
    }
    @Test void urgentGateUsesExactSettlementAndDoesNotClearQueuedOrUnknownEvidence() {
        try (var db=new TradeDatabase(":memory:")) {
            fixture(db,true,true);
            var c=client(buy(),sell());
            when(c.hasDurableSellSafety()).thenReturn(true);
            var gate=new RiskGate();
            var evaluator=new ExitEvaluator(mainProfile(),"alpaca",null,db,c,null,gate,
                    null,null,null,null,null,null,null,1000,null,null,null,null);
            var retry=new RiskGate.UrgentExit("alpaca","SPY",2,"fixture",AT.toEpochMilli());
            gate.urgentExitQueue().put(RiskGate.urgentKey("alpaca","SPY"),retry);
            assertTrue(evaluator.urgentIncidentBlocksEntries("[TEST]"));
            gate.urgentExitQueue().clear();
            when(c.getOpenOrders("SPY")).thenReturn(JSON.createArrayNode(),(JsonNode)null);
            assertTrue(evaluator.urgentIncidentBlocksEntries("[TEST]"),"fresh final evidence unknown");
            when(c.getOpenOrders("SPY")).thenReturn(JSON.createArrayNode());
            assertFalse(evaluator.urgentIncidentBlocksEntries("[TEST]"));
            assertNull(db.getBrokerEntryIntent("alpaca","SPY"));
            assertTrue(db.unresolvedUrgentExits("alpaca").isEmpty());
        }
    }

    @Test void matchingBrokerLookupsCannotOverrideConflictingOrDuplicateLocalIdentity(@TempDir Path temp) throws Exception {
        for (String change : List.of("UPDATE trades SET entry_broker_order_id='different'",
                    "UPDATE broker_exit_intents SET trade_id=999",
                    "UPDATE trades SET entry_fill_pending=1",
                    "INSERT INTO trades(symbol,strategy,profile,broker,entry_time,entry_price,quantity,status,entry_client_order_id) SELECT symbol,strategy,profile,broker,entry_time,entry_price,quantity,status,entry_client_order_id FROM trades")) {
            var path=temp.resolve("local-"+Integer.toUnsignedString(change.hashCode())+".db");
            try (var db=new TradeDatabase(path.toString())) {
                var entry=fixture(db,true,true); var incident=db.unresolvedUrgentExits("alpaca").getFirst();
                try(var other=java.sql.DriverManager.getConnection("jdbc:sqlite:"+path);var q=other.createStatement()) {
                    q.executeUpdate(change);
                }
                assertFalse(TerminalPartialSettlement.resolve(db,client(buy(),sell()),entry,incident),change);
                assertEquals(entry,db.getBrokerEntryIntent("alpaca","SPY"));
                assertEquals(List.of(incident),db.unresolvedUrgentExits("alpaca"));
            }
        }
    }

    @Test void atomicRollbackIfUrgentDeleteFails(@TempDir Path temp) throws Exception {
        var p=temp.resolve("settle.db");
        try(var db=new TradeDatabase(p.toString())) {
            var entry=fixture(db,true,true); var incident=db.unresolvedUrgentExits("alpaca").getFirst();
            try(var other=java.sql.DriverManager.getConnection("jdbc:sqlite:"+p);var q=other.createStatement()) {
                q.execute("CREATE TRIGGER fail_delete BEFORE DELETE ON urgent_exit_incidents BEGIN SELECT RAISE(ABORT,'fixture'); END");
            }
            assertThrows(IllegalStateException.class,()->TerminalPartialSettlement.resolve(db,client(buy(),sell()),entry,incident));
            assertEquals(entry,db.getBrokerEntryIntent("alpaca","SPY"));
            assertEquals(List.of(incident),db.unresolvedUrgentExits("alpaca"));
        }
    }
}
