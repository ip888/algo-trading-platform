package com.trading.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.trading.api.BrokerClient;
import com.trading.api.ResilientBrokerClient;
import com.trading.persistence.TradeDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UrgentExitRestartSafetyTest extends ProfileManagerTestBase {
    @Test void lostSellAfterConfirmedCancelMustNotStrandLongAcrossRestart(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        var stopWorking = new AtomicBoolean(true);
        JsonNode stop = MAPPER.readTree("""
            [{"id":"stop-1","symbol":"SPY","side":"sell","qty":"2","filled_qty":"0",
              "type":"stop","status":"new","stop_price":"99"}]
            """);
        when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
        when(broker.getOpenOrders("SPY")).thenAnswer(i -> stopWorking.get() ? stop : MAPPER.createArrayNode());
        doAnswer(i -> { stopWorking.set(false); return null; }).when(broker).cancelOrder("stop-1");
        when(broker.getOrderById("stop-1")).thenReturn(MAPPER.readTree("""
            {"id":"stop-1","status":"canceled","filled_qty":"0"}
            """));
        // The POST never reached the broker. From the caller's perspective this
        // timeout is indistinguishable from an accepted order with a lost response.
        doThrow(new IllegalStateException("transport timeout"))
            .when(broker).placeOrderTracked(eq("SPY"), eq(2d), eq("sell"), eq("market"), eq("day"), isNull(), anyString());
        when(broker.getOrderByClientOrderId(anyString())).thenReturn(MAPPER.createObjectNode());
        doAnswer(i -> { stopWorking.set(true); return null; }).when(broker).placeNativeStopOrder(eq("SPY"), eq(2d), anyDouble());

        String dbPath = directory.resolve("restart.db").toString();
        for (int process = 0; process < 2; process++) {
            try (var db = new TradeDatabase(dbPath)) {
                var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
                client.enableDurableSellSafety(db, "alpaca");
                var gate = new RiskGate();
                // Queue again explicitly to exercise even the best case after process loss.
                gate.urgentExitQueue().put("alpaca:SPY", new RiskGate.UrgentExit("alpaca", "SPY", 2,
                        "urgent full exit", System.currentTimeMillis()));
                var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, gate,
                        null, null, null, null, null, null, null, 1000, null, null, null, null);
                evaluator.drainUrgentExitQueue("[MAIN]");
                if (!stopWorking.get()) assertNotNull(db.getBrokerExitIntent("alpaca", "SPY"));
            }
        }
        verify(broker, atMostOnce()).placeOrderTracked(eq("SPY"), eq(2d), eq("sell"), eq("market"), eq("day"), isNull(), anyString());
        assertTrue(stopWorking.get(), "Broker still holds 2 shares with no active protective stop after restart");
    }
}
