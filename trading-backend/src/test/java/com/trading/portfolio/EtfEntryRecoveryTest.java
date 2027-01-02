package com.trading.portfolio;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.api.model.Position;
import com.trading.persistence.TradeDatabase;
import com.trading.strategy.EtfEconomics;
import com.trading.strategy.IntradayEngine;
import com.trading.strategy.RankedUniverse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import static com.trading.analysis.MarketRegimeDetector.MarketRegime.WEAK_BEAR;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EtfEntryRecoveryTest extends ProfileManagerTestBase {
    private static final Instant EDGE = Instant.parse("2026-12-10T15:30:00Z");
    private static final String CLIENT_ID = "atp_etf_test";
    private static final String PARENT = "broker-test-id";

    private RankedUniverse.Pick pick() {
        return new RankedUniverse.Pick("SPY",WEAK_BEAR,EDGE,100,"UP",
                List.of(new IntradayEngine.Proposal("TREND",.8,true,"fixture"),
                        new IntradayEngine.Proposal("MOMENTUM",.9,true,"fixture")),1e6,.005);
    }

    @Test void expiryAtExactBoundaryReleasesOnlyThisUnsubmittedIntent(@TempDir Path dir) throws Exception {
        setUpCommon();
        var evidence=pick();
        var model=EtfEconomics.admit(evidence,"SPY",WEAK_BEAR,EDGE).model();
        assertNotNull(model);
        try(var db=new TradeDatabase(dir.resolve("intents.db").toString())) {
            setField("database",db);
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY",CLIENT_ID,3,99,102,"FAST"));
            assertTrue(db.claimBrokerEntryIntent("alpaca","QQQ","other",2,99,102,"NORMAL"));
            clearInvocations(mockClient);
            assertTrue(profileManager.validateUnsubmittedEtf("SPY",CLIENT_ID,WEAK_BEAR,model,
                    evidence,EDGE.plusSeconds(119).plusNanos(999_999_999)));
            assertNotNull(db.getBrokerEntryIntent("alpaca","SPY"));
            assertFalse(profileManager.validateUnsubmittedEtf("SPY",CLIENT_ID,WEAK_BEAR,model,
                    evidence,EDGE.plusSeconds(120)));
            assertNull(db.getBrokerEntryIntent("alpaca","SPY"));
            assertNotNull(db.getBrokerEntryIntent("alpaca","QQQ"));
            verifyNoInteractions(mockClient);
            assertFalse(ProfileManager.validEtfEvidence("SPY",WEAK_BEAR,model,null,EDGE));
        }
    }

    private ObjectNode order(String status, int filled, String price) {
        var value=MAPPER.createObjectNode();
        value.put("id",PARENT).put("client_order_id",CLIENT_ID)
                .put("symbol","SPY").put("side","buy").put("qty","3")
                .put("filled_qty",Integer.toString(filled)).put("filled_avg_price",price)
                .put("status",status);
        return value;
    }

    private Position pos(int qty,double price) {
        return new Position("SPY",qty,qty*price,price,0,"long");
    }

    private boolean reconcile() throws Exception {
        Method m=ProfileManager.class.getDeclaredMethod("reconcilePortfolioWithBroker",String.class);
        m.setAccessible(true);
        return (boolean) m.invoke(profileManager,"[MAIN]");
    }

    @Test void exactPartialObservationThenRestartAndFullFillPreservesOneLot(@TempDir Path dir) throws Exception {
        String path=dir.resolve("reconcile.db").toString();
        setUpCommon();
        long row;
        Instant firstObservation;
        try(var db=new TradeDatabase(path)) {
            setField("database",db);
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY",CLIENT_ID,3,99,102,"FAST"));
            when(mockClient.hasDurableSellSafety()).thenReturn(true);
            when(mockClient.getPositions()).thenReturn(List.of(pos(1,100)));
            when(mockClient.getOrderByClientOrderId(CLIENT_ID)).thenReturn(order("partially_filled",1,"100"));
            assertFalse(reconcile()); // actual holdings under protection, but entry evidence incomplete
            var lot=db.openReconciliationLots("alpaca").getFirst();
            row=lot.id(); firstObservation=lot.entryTime();
            assertEquals(CLIENT_ID,lot.entryClientId());
            assertEquals(PARENT,lot.entryBrokerOrderId());
            assertTrue(lot.entryFillPending());
            assertEquals(1,lot.quantity());
            assertEquals(1,portfolio.getPosition("SPY").orElseThrow().quantity());
            assertFalse(db.fastEtfEntry("alpaca","SPY",lot.entryTime(),100,1));
        }
        setUpCommon(); // fresh process state; only SQLite is carried across
        try(var db=new TradeDatabase(path)) {
            setField("database",db);
            when(mockClient.hasDurableSellSafety()).thenReturn(true);
            when(mockClient.getPositions()).thenReturn(List.of(pos(1,100)));
            when(mockClient.getOrderByClientOrderId(CLIENT_ID)).thenReturn(order("partially_filled",1,"100"));
            assertFalse(reconcile());
            var lot=db.openReconciliationLots("alpaca").getFirst();
            assertEquals(row,lot.id());
            assertEquals(firstObservation,lot.entryTime()); // same cumulative observation is idempotent
            assertEquals("FAST",db.getBrokerEntryIntent("alpaca","SPY").etfBand());
            when(mockClient.getPositions()).thenReturn(List.of(pos(3,100.5)));
            when(mockClient.getOrderByClientOrderId(CLIENT_ID)).thenReturn(order("filled",3,"100.5"));
            assertTrue(reconcile());
            var finalized=db.openReconciliationLots("alpaca").getFirst();
            assertEquals(row,finalized.id());
            assertEquals(3,finalized.quantity()); assertEquals(100.5,finalized.price());
            assertEquals(CLIENT_ID,finalized.entryClientId());
            assertFalse(finalized.entryFillPending());
            assertTrue(db.fastEtfEntry("alpaca","SPY",finalized.entryTime(),100.5,3));
            assertEquals(3,portfolio.getPosition("SPY").orElseThrow().quantity());
            assertEquals(99,portfolio.getPosition("SPY").orElseThrow().stopLoss());
            assertTrue(reconcile()); // terminal replay no second row
            assertEquals(1,db.openReconciliationLots("alpaca").size());
            verify(mockClient,never()).placeBracketOrderTracked(anyString(),anyDouble(),anyString(),
                    anyDouble(),anyDouble(),nullable(Double.class),nullable(Double.class),anyString());
        }
    }

    @Test void exactTerminalPartialDoesNotInventRemainderAndRetainsIntent(@TempDir Path dir) throws Exception {
        setUpCommon();
        try(var db=new TradeDatabase(dir.resolve("terminal.db").toString())) {
            setField("database",db);
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY",CLIENT_ID,3,99,102,"FAST"));
            when(mockClient.hasDurableSellSafety()).thenReturn(true);
            when(mockClient.getPositions()).thenReturn(List.of(pos(2,100)));
            when(mockClient.getOrderByClientOrderId(CLIENT_ID)).thenReturn(order("expired",2,"100"));
            assertTrue(reconcile());
            var lot=db.openReconciliationLots("alpaca").getFirst();
            assertEquals(2,lot.quantity());
            assertEquals(CLIENT_ID,lot.entryClientId()); assertFalse(lot.entryFillPending());
            assertTrue(db.fastEtfEntry("alpaca","SPY",lot.entryTime(),100,2));
            assertNotNull(db.getBrokerEntryIntent("alpaca","SPY"));
            assertFalse(db.claimBrokerEntryIntent("alpaca","SPY","duplicate",1,99,102,"FAST"));
            assertTrue(reconcile()); assertEquals(1,db.openReconciliationLots("alpaca").size());
        }
    }

    @Test void mismatchedOrUnavailableBrokerEvidenceCannotLinkOrInventLot(@TempDir Path dir) throws Exception {
        setUpCommon();
        try(var db=new TradeDatabase(dir.resolve("unverified.db").toString())) {
            setField("database",db);
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY",CLIENT_ID,3,99,102,"FAST"));
            when(mockClient.hasDurableSellSafety()).thenReturn(true);
            when(mockClient.getPositions()).thenReturn(List.of(pos(2,100)));
            when(mockClient.getOrderByClientOrderId(CLIENT_ID)).thenReturn(order("filled",3,"100"));
            assertFalse(reconcile());
            when(mockClient.getOrderByClientOrderId(CLIENT_ID)).thenReturn(order("partially_filled",2,"100").put("client_order_id","other"));
            assertFalse(reconcile());
            when(mockClient.getOrderByClientOrderId(CLIENT_ID)).thenThrow(new IllegalStateException("fixture unavailable"));
            assertFalse(reconcile());
            assertTrue(db.openReconciliationLots("alpaca").isEmpty());
            assertNotNull(db.getBrokerEntryIntent("alpaca","SPY"));
        }
    }

    @Test void verifiedFillOutsideOriginalRiskLevelsStaysExplicitlyHeld(@TempDir Path dir) throws Exception {
        setUpCommon();
        try(var db=new TradeDatabase(dir.resolve("risk-conflict.db").toString())) {
            setField("database",db);
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY",CLIENT_ID,3,99,102,"FAST"));
            when(mockClient.hasDurableSellSafety()).thenReturn(true);
            when(mockClient.getPositions()).thenReturn(List.of(pos(2,103)));
            when(mockClient.getOrderByClientOrderId(CLIENT_ID)).thenReturn(order("expired",2,"103"));
            assertFalse(reconcile());
            var field=ProfileManager.class.getDeclaredField("reportedRecoveryRiskConflicts");
            field.setAccessible(true);
            assertEquals(java.util.Set.of("SPY"),field.get(profileManager));
            assertFalse(reconcile());
            assertEquals(java.util.Set.of("SPY"),field.get(profileManager));
            assertTrue(db.openReconciliationLots("alpaca").isEmpty());
            assertEquals(102,db.getBrokerEntryIntent("alpaca","SPY").takeProfit());
            assertEquals("SUBMITTING",db.getBrokerEntryIntent("alpaca","SPY").state());
            verify(mockClient,never()).placeBracketOrderTracked(anyString(),anyDouble(),anyString(),
                    anyDouble(),anyDouble(),nullable(Double.class),nullable(Double.class),anyString());
        }
    }

    @Test void directlyRecordedFullFillHasDurableBandWithoutSecondReasonWrite() {
        try(var db=new TradeDatabase(":memory:")) {
            assertTrue(db.claimBrokerEntryIntent("alpaca","SPY",CLIENT_ID,3,99,102,"FAST"));
            db.recordTradeWithContext("SPY","MACD","MAIN","alpaca",EDGE,100,3,99,102,
                    "WEAK_BEAR",20,.3,CLIENT_ID);
            assertTrue(db.fastEtfEntry("alpaca","SPY",EDGE,100,3));
            assertFalse(db.fastEtfEntry("alpaca","SPY",EDGE,100,2));
        }
    }
}
