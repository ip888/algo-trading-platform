package com.trading.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.api.ResilientBrokerClient;
import com.trading.api.model.Position;
import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProtectedExitAmendmentTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ResilientBrokerClient broker = mock(ResilientBrokerClient.class,
            withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    @TempDir Path dir;

    private ObjectNode leg(String id, String type) {
        return json.createObjectNode().put("id", id).put("symbol", "SPY").put("side", "sell")
                .put("type", type).put("status", "new").put("qty", "2").put("filled_qty", "0");
    }

    private ArrayNode setup(TradeDatabase db) {
        db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(30),
                100, 2, 99, 102, "UNKNOWN", 10, 50, "entry");
        var parent = json.createObjectNode().put("id", "parent").put("client_order_id", "entry")
                .put("side", "buy").put("symbol", "SPY").put("order_class", "bracket")
                .put("status", "filled").put("qty", "2").put("filled_qty", "2");
        var legs = parent.putArray("legs");
        legs.add(leg("tp", "limit").put("limit_price", "102"));
        legs.add(leg("sl", "stop").put("stop_price", "99"));
        when(broker.getOrderByClientOrderId("entry")).thenReturn(parent);
        when(broker.getOrderById("parent")).thenReturn(parent);
        when(broker.getPositions()).thenReturn(List.of(new Position("SPY", 2, 200, 100, 0)));
        when(broker.latestExitQuote("SPY")).thenAnswer(ignored -> {
            var quote = json.createObjectNode().put("symbol", "SPY");
            quote.putObject("quote").put("bp", "100").put("ap", "100.01").put("bs", 1).put("as", 1)
                    .put("t", Instant.now().toString());
            return quote;
        });
        return legs.deepCopy();
    }

    @Test void linkedLimitAmendedOnceStopUntouchedAndLotStillOpen() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            when(broker.amendExitLimit(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class)))
                    .thenAnswer(call -> leg("replacement", "limit").put("replaces", "tp")
                            .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100"));
            ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders);
            var lot = db.openReconciliationLots("alpaca").getFirst();
            assertEquals("replacement", db.getExitAmendment(lot.id()).replacementId());
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "other", 2));
            verify(broker).amendExitLimit(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class));
        }
    }

    @Test void lostAcknowledgementSurvivesRestartAndBlocksOtherSales() {
        String path = dir.resolve("test.db").toString();
        ArrayNode orders;
        try (var db = new TradeDatabase(path)) {
            orders = setup(db);
            when(broker.amendExitLimit(anyString(), anyString(), any(), any())).thenThrow(new IllegalStateException("timeout"));
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
        }
        try (var db = new TradeDatabase(path)) {
            assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "duplicate", 2));
            verify(broker, times(1)).amendExitLimit(anyString(), anyString(), any(), any());
        }
    }

    @Test void staleCrossedOrStopCrossingQuotesCannotMoveTheLimit() {
        var now = Instant.now();
        var quote = json.createObjectNode().put("t", now.toString()).put("bp", "100")
                .put("ap", "100.01").put("bs", "1").put("as", "1");
        var stop = new BigDecimal("99");
        var oldLimit = new BigDecimal("102");
        assertThrows(IllegalStateException.class, () ->
                ProtectedExitAmendment.targetPrice(quote, stop, oldLimit, now.plusSeconds(2)));
        quote.put("ap", "99.99");
        assertThrows(IllegalStateException.class, () ->
                ProtectedExitAmendment.targetPrice(quote, stop, oldLimit, now));
        quote.put("bp", "99.005");
        assertThrows(IllegalStateException.class, () ->
                ProtectedExitAmendment.targetPrice(quote, stop, oldLimit, now));
    }

    @Test void unrelatedOrNonWorkingLegPreventsAmendment() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            var target = (ObjectNode) orders.get(0);
            target.put("id", "unrelated");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
            target.put("id", "tp").put("status","pending_replace");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            verify(broker, never()).amendExitLimit(anyString(), anyString(), any(), any());
        }
    }
}
