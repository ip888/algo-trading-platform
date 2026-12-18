package com.trading.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.api.model.Position;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Immediate BUY booking requires affirmative, mutually consistent broker evidence. */
class ProfileManagerBuyFillIdentityTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CLIENT_ID = "atp_exact_entry";
    private static final String SYMBOL = "SPY";
    private static final double QTY = 2.0;

    private ObjectNode filledOrder() {
        return MAPPER.createObjectNode()
            .put("id", "broker-order-id")
            .put("client_order_id", CLIENT_ID)
            .put("symbol", SYMBOL)
            .put("side", "buy")
            .put("status", "filled")
            .put("qty", "2.000000000")
            .put("filled_qty", "2")
            .put("filled_avg_price", "410.25");
    }

    private double price(ObjectNode order) {
        return ProfileManager.verifiedBuyFillPrice(order, CLIENT_ID, SYMBOL, QTY);
    }

    @Test
    void exactFilledBuyReturnsBrokerFillPrice() {
        assertEquals(410.25, price(filledOrder()));
        assertEquals(410.25, price(filledOrder().put("qty", 2).put("filled_qty", 2.0)));
    }

    @Test
    void wrongOrMissingOrderIdentityCannotBookFullBuy() {
        assertTrue(Double.isNaN(price(filledOrder().put("client_order_id", "other"))));
        assertTrue(Double.isNaN(price(filledOrder().put("id", ""))));
        assertTrue(Double.isNaN(price(filledOrder().put("id", " broker-order-id "))));
        ObjectNode missingId = filledOrder();
        missingId.remove("id");
        assertTrue(Double.isNaN(price(missingId)));
        assertTrue(Double.isNaN(price(filledOrder().put("symbol", "QQQ"))));
        assertTrue(Double.isNaN(price(filledOrder().put("symbol", "spy"))));
        assertTrue(Double.isNaN(price(filledOrder().put("side", "sell"))));
        assertTrue(Double.isNaN(price(filledOrder().put("side", "BUY"))));
    }

    @Test
    void pendingPartialMalformedAndContradictoryQuantitiesAreDeferred() {
        assertTrue(Double.isNaN(price(filledOrder().put("status", "partially_filled"))));
        assertTrue(Double.isNaN(price(filledOrder().put("qty", "3"))));
        assertTrue(Double.isNaN(price(filledOrder().put("qty", "2.000000000000000001"))));
        assertTrue(Double.isNaN(price(filledOrder().put("filled_qty", "1"))));
        assertTrue(Double.isNaN(price(filledOrder().put("filled_qty", "1.999999999"))));
        assertTrue(Double.isNaN(price(filledOrder().put("filled_qty", "2.000000000000000001"))));
        assertTrue(Double.isNaN(price(filledOrder().put("filled_qty", "NaN"))));
        assertTrue(Double.isNaN(price(filledOrder().put("filled_avg_price", "-1"))));
        assertTrue(Double.isNaN(price(filledOrder().put("filled_avg_price", "Infinity"))));
        assertTrue(Double.isNaN(price(filledOrder().put("filled_avg_price", "unavailable"))));
        assertTrue(Double.isNaN(price(null)));
    }

    private static Position position(String symbol, double quantity, String side) {
        return new Position(symbol, quantity, 820.50, 410.25, 0, side);
    }

    private boolean confirms(List<Position> inventory) {
        return ProfileManager.confirmsWholeBuyPosition(inventory, SYMBOL, QTY);
    }

    @Test
    void exactlyOneCanonicalFullPositionConfirms() {
        assertTrue(confirms(List.of(position("SPY", 2, "long"))));
        assertTrue(confirms(List.of(position("QQQ", 1, "long"), position("SPY", 2, "long"))));
    }

    @Test
    void duplicatedAliasedOversizedOrPartialInventoryDoesNotConfirm() {
        Position exact = position("SPY", 2, "long");
        assertFalse(confirms(List.of(exact, exact)));
        assertFalse(confirms(List.of(exact, position("spy", 2, "long"))));
        assertFalse(confirms(List.of(position("spy", 2, "long"))));
        assertFalse(confirms(List.of(exact, position(" SPY ", 2, "long"))));
        assertFalse(confirms(List.of(position("SPY", 3, "long"))));
        assertFalse(confirms(List.of(position("SPY", 1.999999999, "long"))));
        assertFalse(confirms(List.of(position("SPY", 1, "long"))));
        assertFalse(confirms(List.of(position("SPY", 2, "short"))));
        assertFalse(confirms(List.of(position("SPY", Double.NaN, "long"))));
        assertFalse(confirms(List.of(position("SPY", Double.POSITIVE_INFINITY, "long"))));
        assertFalse(confirms(List.of(position("QQQ", 2, "long"))));
        assertFalse(confirms(List.of()));
        assertFalse(confirms(Arrays.asList(exact, null)));
        assertFalse(confirms(null));
    }
}
