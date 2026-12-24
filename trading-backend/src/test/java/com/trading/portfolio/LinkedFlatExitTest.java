package com.trading.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.api.ResilientBrokerClient;
import com.trading.persistence.TradeDatabase;
import com.trading.persistence.TradeDatabase.ReconciliationLot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LinkedFlatExitTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ResilientBrokerClient broker = mock(ResilientBrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final Instant opened = Instant.parse("2026-12-02T15:30:00Z");
    private final Instant sold = opened.plusSeconds(60);
    private final Instant observed = sold.plusSeconds(10);

    private ReconciliationLot lot(String entry, String exit) {
        return new ReconciliationLot(1, "SPY", opened, 100, 2, 0, entry, exit);
    }

    private ObjectNode sale() {
        return mapper.createObjectNode().put("status","filled").put("symbol","SPY").put("side","sell")
                .put("id","broker-sale").put("client_order_id","exit").put("qty","2").put("filled_qty","2")
                .put("filled_at",sold.toString()).put("filled_avg_price","99");
    }

    @Test void settlementSeparatesAccountingFromReplacementEligibility() {
        var lot=lot("entry",null);
        var next=sale().put("type","limit");
        var stop=sale().put("type","stop").put("id","other").put("status","canceled").put("filled_qty","0");
        var match=FlatExitReconciliation.settlement(next,stop,lot,observed,"exit").orElseThrow();
        assertEquals(new FlatExitReconciliation.Fill(sold,99),match.fill());
        assertTrue(match.entireAmendedTarget());
        assertFalse(FlatExitReconciliation.settlement(next,stop,lot,observed,"other").orElseThrow().entireAmendedTarget());
        next.put("status","canceled").put("filled_qty","0");
        stop.put("status","filled").put("filled_qty","2");
        assertFalse(FlatExitReconciliation.settlement(next,stop,lot,observed,"exit").orElseThrow().entireAmendedTarget());
        stop.put("status","partially_filled").put("filled_qty","1");
        assertTrue(FlatExitReconciliation.settlement(next,stop,lot,observed,"exit").isEmpty());
    }

    @Test void rejectsUnlinkedHistoricalSalesWithoutReadingSymbolHistory() {
        assertTrue(FlatExitReconciliation.linkedFill(broker, lot(null,null), observed).isEmpty());
        verifyNoInteractions(broker);
    }

    @Test void matchedIntentRequiresExactFillSizeTimestampAndIdentity() {
        for (var invalid : java.util.List.of(sale().put("client_order_id","unrelated"),
                sale().put("filled_qty","1"), sale().put("qty","3"), sale().put("status","partially_filled"),
                sale().put("filled_at",opened.minusSeconds(1).toString()), sale().put("filled_at",""),
                sale().put("filled_avg_price","NaN"), sale().put("symbol","QQQ"))) {
            when(broker.getOrderByClientOrderId("exit")).thenReturn(invalid);
            assertTrue(FlatExitReconciliation.linkedFill(broker, lot(null,"exit"), observed).isEmpty());
        }
        when(broker.getOrderByClientOrderId("exit")).thenReturn(sale());
        assertEquals(new FlatExitReconciliation.Fill(sold,99),
                FlatExitReconciliation.linkedFill(broker,lot(null,"exit"),observed).orElseThrow());
    }

    @Test void linkedBracketRequiresTerminalUnfilledSibling() {
        var parent = mapper.createObjectNode().put("id","parent").put("client_order_id","entry")
                .put("side","buy").put("order_class","bracket").put("status","filled")
                .put("symbol","SPY").put("qty","2").put("filled_qty","2");
        var legs = parent.putArray("legs");
        legs.add(sale().put("type", "stop"));
        var sibling = legs.addObject().put("id","tp").put("symbol","SPY").put("side","sell")
                .put("type","limit").put("status","pending_cancel").put("filled_qty","0");
        when(broker.getOrderByClientOrderId("entry")).thenReturn(parent);
        when(broker.getOrderById("parent")).thenReturn(parent);
        assertTrue(FlatExitReconciliation.linkedFill(broker,lot("entry",null),observed).isEmpty());
        sibling.put("status","canceled");
        sibling.remove("type");
        assertTrue(FlatExitReconciliation.linkedFill(broker,lot("entry",null),observed).isEmpty());
        sibling.put("type","limit");
        assertEquals(99,FlatExitReconciliation.linkedFill(broker,lot("entry",null),observed).orElseThrow().price());
    }

    @Test void reconcilesPartialTakeProfitAndResizedStopAtWeightedPrice() {
        var parent = mapper.createObjectNode().put("id","parent").put("client_order_id","entry")
                .put("side","buy").put("order_class","bracket").put("status","filled")
                .put("symbol","SPY").put("qty","2").put("filled_qty","2");
        var legs = parent.putArray("legs");
        var stop = sale().put("id", "stop").put("type", "stop").put("qty", "1").put("filled_qty", "1");
        var target = sale().put("id", "target").put("type", "limit").put("status", "canceled")
                .put("filled_qty", "1").put("filled_avg_price", "105").put("canceled_at", sold.toString());
        legs.add(stop).add(target);
        when(broker.getOrderByClientOrderId("entry")).thenReturn(parent);
        when(broker.getOrderById("parent")).thenReturn(parent);
        var lot = lot("entry", null);
        assertEquals(new FlatExitReconciliation.Fill(sold, 102),
                FlatExitReconciliation.linkedFill(broker, lot, observed).orElseThrow());
        stop.put("qty", "2").put("filled_qty", "2");
        assertTrue(FlatExitReconciliation.linkedFill(broker, lot, observed).isEmpty());
    }

    @Test void replaceTimeoutRecoveredOnlyWithReciprocalOrderIdsAndOneFullFill() {
        var old = sale().put("id", "old").put("type", "limit").put("status", "replaced")
                .put("filled_qty", "0").put("replaced_by", "next");
        var stop = sale().put("id", "stop").put("type", "stop").put("status", "canceled").put("filled_qty", "0");
        var next = sale().put("id", "next").put("type", "limit").put("client_order_id", "patch-id")
                .put("replaces", "old");
        when(broker.getOrderById("old")).thenReturn(old);
        when(broker.getOrderById("stop")).thenReturn(stop);
        when(broker.getOrderById("next")).thenReturn(next);
        var lot = lot("entry", null);
        java.util.function.Supplier<Optional<FlatExitReconciliation.Fill>> read = () ->
                FlatExitReconciliation.amendedFill(broker, lot, observed, "old", "stop", "patch-id", null);
        assertEquals(new FlatExitReconciliation.Fill(sold, 99), read.get().orElseThrow());
        next.put("replaces", "other");
        assertTrue(read.get().isEmpty());
        next.put("replaces", "old");
        old.put("filled_qty", "1");
        assertTrue(read.get().isEmpty());
        old.put("filled_qty", "0");
        stop.put("status", "filled").put("filled_qty", "2");
        assertTrue(read.get().isEmpty());
        stop.put("status", "partially_filled").put("filled_qty", "1");
        assertTrue(read.get().isEmpty());
        stop.put("status", "pending_cancel").put("filled_qty", "0");
        assertTrue(read.get().isEmpty());
    }

    @Test void replacedTakeProfitCanPartiallyFillBeforeResizedStopClosesRemainder() {
        var old = sale().put("id", "old").put("type", "limit").put("status", "replaced")
                .put("filled_qty", "0").put("replaced_by", "next");
        var stop = sale().put("id", "stop").put("type", "stop").put("qty", "1").put("filled_qty", "1");
        var next = sale().put("id", "next").put("type", "limit").put("client_order_id", "patch-id")
                .put("replaces", "old").put("status", "canceled").put("filled_qty", "1")
                .put("filled_avg_price", "105").put("canceled_at", sold.toString());
        when(broker.getOrderById("old")).thenReturn(old);
        when(broker.getOrderById("stop")).thenReturn(stop);
        when(broker.getOrderById("next")).thenReturn(next);
        var lot = lot("entry", null);
        assertEquals(new FlatExitReconciliation.Fill(sold, 102),
                FlatExitReconciliation.amendedFill(broker, lot, observed, "old", "stop", "patch-id", "next")
                        .orElseThrow());
        old.put("filled_qty", "1");
        assertTrue(FlatExitReconciliation.amendedFill(broker, lot, observed, "old", "stop", "patch-id", "next").isEmpty());
    }

    @Test void originalLegCanFillBeforeAmendmentReachesVenue() {
        var old = sale().put("id", "old").put("type", "limit");
        var stop = sale().put("id", "stop").put("type", "stop").put("status", "canceled").put("filled_qty", "0");
        when(broker.getOrderById("old")).thenReturn(old);
        when(broker.getOrderById("stop")).thenReturn(stop);
        assertEquals(99, FlatExitReconciliation.amendedFill(broker, lot("entry", null), observed,
                "old", "stop", "patch-id", null).orElseThrow().price());
        assertTrue(FlatExitReconciliation.amendedFill(broker, lot("entry", null), observed,
                "old", "stop", "patch-id", "unexpected-successor").isEmpty());
    }

    @Test void openBracketPartialFillRequiresMatchingResidualStop() {
        var parent = mapper.createObjectNode().put("id","parent").put("client_order_id","entry")
                .put("side","buy").put("order_class","bracket").put("status","filled")
                .put("symbol","SPY").put("qty","2").put("filled_qty","2");
        var legs = parent.putArray("legs");
        var target = sale().put("id", "target").put("type", "limit").put("status", "partially_filled")
                .put("filled_qty", "1").put("filled_avg_price", "105");
        var stop = sale().put("id", "stop").put("type", "stop").put("status", "new")
                .put("qty", "1").put("filled_qty", "0").put("stop_price", "98");
        legs.add(target).add(stop);
        when(broker.getOrderByClientOrderId("entry")).thenReturn(parent);
        when(broker.getOrderById("parent")).thenReturn(parent);
        // Parent nesting establishes lineage, while an independent symbol
        // open-order response establishes current remaining protection.
        when(broker.getOpenOrders("SPY")).thenReturn(legs.deepCopy());
        var lot = lot("entry", null);
        assertEquals(new FlatExitReconciliation.PartialTakeProfit("target", 1, 105, true),
                FlatExitReconciliation.partialTakeProfit(broker, lot, 1).orElseThrow());
        assertTrue(FlatExitReconciliation.partialTakeProfit(broker, lot, 1.5).isEmpty());
        stop.put("qty", "2");
        var unprotected = FlatExitReconciliation.partialTakeProfit(broker, lot, 1).orElseThrow();
        assertEquals(1, unprotected.quantity());
        assertFalse(unprotected.stopConfirmed());
        stop.put("qty", "1").put("status", "pending_replace");
        assertFalse(FlatExitReconciliation.partialTakeProfit(broker, lot, 1).orElseThrow().stopConfirmed());
        stop.put("status", "new").put("stop_price", true);
        assertEquals(new FlatExitReconciliation.PartialTakeProfit("target", 1, 105, false),
                FlatExitReconciliation.partialTakeProfit(broker, lot, 1).orElseThrow());
        stop.put("stop_price", 98.0);
        assertTrue(FlatExitReconciliation.partialTakeProfit(broker, lot, 1).orElseThrow().stopConfirmed());
        target.put("replaces", "another-target");
        assertTrue(FlatExitReconciliation.partialTakeProfit(broker, lot, 1).isEmpty());
    }

    @Test void fractionalProceedsCannotStayFlatWhenVolumeGrows(@TempDir Path dir) {
        try (var db = new TradeDatabase(dir.resolve("decimal.db").toString())) {
            db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", opened, 100, 2, 99, 102,
                    "UNKNOWN", 10, 50, "entry");
            var lot = db.openReconciliationLots("alpaca").getFirst();
            assertTrue(db.checkpointPartialTakeProfit("alpaca", lot, "target", 0.29, 100));
            assertFalse(db.checkpointPartialTakeProfit("alpaca", lot, "target", 1, 29));
            assertEquals(0.29, db.openReconciliationLots("alpaca").getFirst().observedTargetQty());
            assertTrue(db.checkpointPartialTakeProfit("alpaca", lot, "target", 1, 29.01));
        }
    }

    @Test void cumulativePartialObservationSurvivesRestartWithoutBookingAgain(@TempDir Path dir) {
        String path = dir.resolve("bracket.db").toString();
        ReconciliationLot lot;
        try (var db = new TradeDatabase(path)) {
            db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", opened, 100, 2, 99, 102,
                    "UNKNOWN", 10, 50, "entry");
            lot = db.openReconciliationLots("alpaca").getFirst();
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "unexplained-residual", 1.5));
            assertTrue(db.checkpointPartialTakeProfit("alpaca", lot, "target", 0.5, 104));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "observed-residual", 1.5));
        }
        try (var db = new TradeDatabase(path)) {
            assertTrue(db.checkpointPartialTakeProfit("alpaca", lot, "target", 0.5, 104));
            assertFalse(db.checkpointPartialTakeProfit("alpaca", lot, "target", 0.5, 105));
            assertFalse(db.checkpointPartialTakeProfit("alpaca", lot, "other", 1, 105));
            assertTrue(db.checkpointPartialTakeProfit("alpaca", lot, "target", 1, 105));
            assertFalse(db.checkpointPartialTakeProfit("alpaca", lot, "target", 1.5, 60));
            assertFalse(db.checkpointPartialTakeProfit("alpaca", lot, "target", 1.5, 70));
            assertFalse(db.checkpointPartialTakeProfit("alpaca", lot, "target", 0.5, 104));
            assertEquals(0, db.openReconciliationLots("alpaca").getFirst().alreadySold());
            assertFalse(db.closeReconciledLot("alpaca", lot, sold, 102));
            var current = db.openReconciliationLots("alpaca").getFirst();
            assertEquals("target", current.observedTargetId());
            assertEquals(1.0, current.observedTargetQty());
            assertTrue(db.closeReconciledLot("alpaca", current, sold, 102));
            assertFalse(db.closeReconciledLot("alpaca", lot, sold, 102));
            assertFalse(db.checkpointPartialTakeProfit("alpaca", lot, "target", 1, 105));
        }
    }

    @Test void terminalBracketMustIncludePersistedPartialFillEvidence() {
        var parent = mapper.createObjectNode().put("id", "parent").put("client_order_id", "entry")
                .put("side", "buy").put("order_class", "bracket").put("status", "filled")
                .put("symbol", "SPY").put("qty", "2").put("filled_qty", "2");
        var legs = parent.putArray("legs");
        var target = sale().put("id", "target").put("type", "limit").put("status", "canceled").put("filled_qty", "1")
                .put("filled_avg_price", "105").put("canceled_at", sold.toString());
        legs.add(target).add(sale().put("id", "stop").put("type", "stop").put("qty", "1").put("filled_qty", "1"));
        when(broker.getOrderByClientOrderId("entry")).thenReturn(parent);
        when(broker.getOrderById("parent")).thenReturn(parent);
        var checkpoint = new ReconciliationLot(1, "SPY", opened, 100, 2, 0, "entry", null,
                "target", 1, 105);
        assertEquals(102, FlatExitReconciliation.linkedFill(broker, checkpoint, observed).orElseThrow().price());
        var stop = (com.fasterxml.jackson.databind.node.ObjectNode) legs.get(1);
        stop.put("qty", "0.5").put("filled_qty", "0.5");
        target.put("filled_qty", "1.5").put("filled_avg_price", "60");
        assertTrue(FlatExitReconciliation.linkedFill(broker, checkpoint, observed).isEmpty());
        target.put("filled_avg_price", "70");
        assertTrue(FlatExitReconciliation.linkedFill(broker, checkpoint, observed).isEmpty());
        target.put("filled_avg_price", "100");
        assertTrue(FlatExitReconciliation.linkedFill(broker, checkpoint, observed).isPresent());
        stop.put("qty", "1").put("filled_qty", "1");
        target.put("filled_qty", "1").put("filled_avg_price", "104");
        assertTrue(FlatExitReconciliation.linkedFill(broker, checkpoint, observed).isEmpty());
        target.put("filled_avg_price", "105").put("id", "unrelated");
        assertTrue(FlatExitReconciliation.linkedFill(broker, checkpoint, observed).isEmpty());
    }

    @Test void legacyLotRequiresAnAccountedResidualBeforeClaimingSell(@TempDir Path dir) {
        try (var db = new TradeDatabase(dir.resolve("legacy-residual.db").toString())) {
            db.recordTrade("SPY", "buy", "MAIN", "alpaca", opened, 100, 2, 99, 102);
            assertNull(db.openReconciliationLots("alpaca").getFirst().entryClientId());
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "unaccounted", 1.5));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));

            db.recordPartialExitFill("SPY", "alpaca", 0.5, 105);
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "accounted", 1.5));
        }
    }

    @Test void sellClaimUsesTotalRemainingQuantityAcrossLots(@TempDir Path dir) {
        try (var db = new TradeDatabase(dir.resolve("multiple-lots.db").toString())) {
            db.recordTrade("SPY", "buy", "MAIN", "alpaca", opened, 100, 1, 99, 102);
            db.recordTrade("SPY", "buy", "MAIN", "alpaca", opened.plusSeconds(1), 101, 2, 99, 103);
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "single-lot", 2));
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "all-lots", 3));
        }
    }

    @Test void legacyLotRequiresExactAcknowledgedBracketEvidenceAndClosesOnlyOnce(@TempDir Path dir) {
        String entryId = "atp_legacy";
        var parent = mapper.createObjectNode().put("id", "parent").put("client_order_id", entryId)
                .put("side", "buy").put("order_class", "bracket").put("status", "filled")
                .put("symbol", "SPY").put("qty", "2").put("filled_qty", "2")
                .put("filled_avg_price", "100.00").put("filled_at", opened.minusSeconds(24).toString());
        parent.putArray("legs").add(sale().put("type", "stop")).addObject().put("id", "tp")
                .put("symbol", "SPY").put("side", "sell").put("type", "limit")
                .put("status", "canceled").put("filled_qty", "0");
        when(broker.getOrderByClientOrderId(entryId)).thenReturn(parent);
        when(broker.getOrderById("parent")).thenReturn(parent);

        try (var db = new TradeDatabase(dir.resolve("legacy.db").toString())) {
            assertTrue(db.claimBrokerEntryIntent("alpaca", "SPY", entryId, 2, 99, 102));
            db.recordTrade("SPY", "buy", "MAIN", "alpaca", opened, 100, 2, 99, 102);
            var lot = db.openReconciliationLots("alpaca").getFirst();
            assertTrue(FlatExitReconciliation.legacyBracketFill(broker, lot, observed,
                    db.getBrokerEntryIntent("alpaca", "SPY")).isEmpty());
            db.updateBrokerEntryIntent("alpaca", "SPY", entryId, "ACKNOWLEDGED");
            var intent = db.getBrokerEntryIntent("alpaca", "SPY");

            parent.put("filled_avg_price", "100.01");
            assertTrue(FlatExitReconciliation.legacyBracketFill(broker, lot, observed, intent).isEmpty());
            parent.put("filled_avg_price", "100.00").put("filled_at", opened.minusSeconds(61).toString());
            assertTrue(FlatExitReconciliation.legacyBracketFill(broker, lot, observed, intent).isEmpty());
            parent.put("filled_at", opened.minusSeconds(24).toString());

            var fill = FlatExitReconciliation.legacyBracketFill(broker, lot, observed, intent).orElseThrow();
            assertEquals(new FlatExitReconciliation.Fill(sold, 99.0), fill);
            assertFalse(db.closeReconciledLot("alpaca", lot, fill.time(), fill.price(), "different_order"));
            assertTrue(db.closeReconciledLot("alpaca", lot, fill.time(), fill.price(), entryId));
            assertFalse(db.closeReconciledLot("alpaca", lot, fill.time(), fill.price(), entryId));
            assertTrue(db.openReconciliationLots("alpaca").isEmpty());
        }
    }

    @Test void exitIntentIsBoundToTheExactOpenLotAndBookingIsIdempotent(@TempDir Path dir) {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            db.recordTradeWithContext("SPY","buy","MAIN","alpaca",opened,100,2,99,102,"UNKNOWN",10,50,"entry");
            assertTrue(db.claimBrokerExitIntent("alpaca","SPY","exit",2));
            var trade = db.openReconciliationLots("alpaca").getFirst();
            assertEquals("entry",trade.entryClientId());
            assertEquals("exit",trade.exitClientId());
            assertTrue(db.closeReconciledLot("alpaca",trade,sold,99));
            assertFalse(db.closeReconciledLot("alpaca",trade,sold,99));
            db.recordTrade("SPY","buy","MAIN","alpaca",observed,99,2,98,101);
            assertNull(db.openReconciliationLots("alpaca").getFirst().exitClientId());
        }
    }
}
