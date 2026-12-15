package com.trading.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PositionProtectionAuditorSafetyTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void deferringAnExitRequiresAStringOrderIdAndNumericStopPrice() {
        var orders = JSON.createArrayNode();
        var stop = orders.addObject().put("symbol", "SPY").put("side", "sell").put("type", "stop")
            .put("status", "new").put("qty", "1").put("stop_price", "0.95").put("id", false);
        assertFalse(PositionProtectionAuditor.hasMatchingStopMarket(orders, "SPY", 1, 0.95));
        stop.put("id", "working-stop").put("stop_price", true);
        assertFalse(PositionProtectionAuditor.hasMatchingStopMarket(orders, "SPY", 1, 0.95));
        stop.put("stop_price", "0.95");
        assertTrue(PositionProtectionAuditor.hasMatchingStopMarket(orders, "SPY", 1, 0.95));
    }

    @Test
    void stopMustBeActiveSellCoveringActualQuantity() throws Exception {
        var orders = JSON.readTree("""
            [
              {"symbol":"SPY","side":"buy","type":"stop","status":"new","qty":"10"},
              {"symbol":"SPY","side":"sell","type":"stop","status":"canceled","qty":"10"},
              {"id":"s","stop_price":"90","symbol":"SPY","side":"sell","type":"stop","status":"new","qty":"1","filled_qty":"0"}
            ]
            """);
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 2));
        assertTrue(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 1));
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "QQQ", 1));
    }

    @Test
    void partiallyFilledStopOnlyCoversRemainingQuantity() throws Exception {
        var orders = JSON.readTree("""
            [{"id":"s","stop_price":"90","symbol":"SPY","side":"sell","type":"stop_limit","status":"partially_filled",
              "qty":"3","filled_qty":"1"}]
            """);
        assertTrue(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 2));
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 3));
    }

    @Test
    void oversizedProtectiveLegsDoNotConfirmProtectionAfterPartialExit() throws Exception {
        var orders = JSON.readTree("""
            [{"id":"s","symbol":"SPY","side":"sell","type":"stop","status":"new",
              "qty":"3","filled_qty":"0","stop_price":"90"},
             {"symbol":"SPY","side":"sell","type":"limit","status":"partially_filled",
              "qty":"4","filled_qty":"1"}]
            """);
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 2));
        assertFalse(PositionProtectionAuditor.hasCoveringBrokerStopAtPrice(orders, "SPY", 2, 90));
        assertFalse(PositionProtectionAuditor.hasSufficientTakeProfit(orders, "SPY", 2));
        assertTrue(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 3));
        assertTrue(PositionProtectionAuditor.hasSufficientTakeProfit(orders, "SPY", 3));
    }

    @Test
    void malformedAndMissingOrdersCannotProveProtection() throws Exception {
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(JSON.readTree("{}"), "SPY", 1));
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(JSON.readTree("[]"), "SPY", 1));
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(JSON.readTree("""
            [{"id":"s","symbol":"SPY","side":"sell","type":"stop","status":"new","qty":"unknown"}]
            """), "SPY", 1));
    }

    @Test
    void inconsistentFillEvidenceCannotProveProtection() throws Exception {
        var orders = JSON.createArrayNode();
        var stop = orders.addObject().put("symbol", "SPY").put("side", "sell")
            .put("id", "s").put("stop_price", "90").put("type", "stop").put("status", "partially_filled").put("qty", "2");
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 1));
        stop.putNull("filled_qty");
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 1));
        for (String fill : new String[]{"", "-1", "0", "2", "3", "NaN"}) {
            stop.put("filled_qty", fill);
            assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 1), fill);
        }
        stop.put("status", "new").put("filled_qty", "0.5");
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 1));
    }

    @Test
    void fractionalShortfallCannotBeRoundedIntoFullProtection() throws Exception {
        var orders = JSON.readTree("""
            [{"symbol":"SPY","side":"sell","type":"limit","status":"partially_filled",
              "qty":"1.000000002","filled_qty":"0.000000001"}]
            """);
        assertTrue(PositionProtectionAuditor.hasSufficientTakeProfit(orders, "SPY", 1.000000001));
        assertFalse(PositionProtectionAuditor.hasSufficientTakeProfit(orders, "SPY", 1.000000002));
    }

    @Test
    void heldBracketStopDoesNotProtectPartiallyFilledParent() throws Exception {
        var heldOrders = JSON.readTree("""
            [{"symbol":"SPY","side":"sell","type":"stop","status":"held",
              "qty":"3","filled_qty":"0"}]
            """);
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(heldOrders, "SPY", 1));
        var acceptedOrders = JSON.readTree("""
            [{"symbol":"SPY","side":"sell","type":"stop","status":"accepted",
              "qty":"3","filled_qty":"0"}]
            """);
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(acceptedOrders, "SPY", 1));
    }

    @Test
    void takeProfitMustBeLimitSellWithSufficientQuantity() throws Exception {
        var orders = JSON.readTree("""
            [{"symbol":"SPY","side":"sell","type":"limit","status":"new","qty":"4"}]
            """);
        assertTrue(PositionProtectionAuditor.hasSufficientTakeProfit(orders, "SPY", 4));
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 4));
        assertFalse(PositionProtectionAuditor.hasSufficientTakeProfit(orders, "SPY", 5));
    }

    @Test
    void entryGateRequiresIdentifiablePositiveStop() {
        var orders = JSON.createArrayNode();
        var stop = orders.addObject().put("symbol", "SPY").put("side", "sell").put("type", "stop")
            .put("status", "new").put("qty", "2").put("stop_price", "90");
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 2));
        stop.put("id", "s1").remove("stop_price");
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 2));
        for (String price : new String[]{"", "0", "-1", "NaN", "Infinity"}) {
            stop.put("stop_price", price);
            assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 2), price);
        }
        stop.put("stop_price", "89.99999999999999999");
        assertFalse(PositionProtectionAuditor.hasMatchingStopMarket(orders, "SPY", 2, 90));
    }

    @Test
    void conflictingActiveStopsCannotProveResidualCoverageInEitherOrder() {
        var orders = JSON.createArrayNode();
        var stop = orders.addObject().put("symbol", "SPY").put("side", "sell").put("type", "stop")
            .put("status", "new").put("qty", "2").put("stop_price", "90").put("id", "s1");
        orders.add(stop.deepCopy().put("type", "limit").put("id", "tp"));
        assertTrue(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 2));
        orders.add(stop.deepCopy().put("id", "s2").put("qty", "1"));
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(orders, "SPY", 2));
        assertFalse(PositionProtectionAuditor.hasMatchingStopMarket(orders, "SPY", 2, 90));
        assertFalse(PositionProtectionAuditor.hasSufficientBrokerStop(
            JSON.createArrayNode().add(orders.get(2)).add(stop), "SPY", 2));
    }
}
