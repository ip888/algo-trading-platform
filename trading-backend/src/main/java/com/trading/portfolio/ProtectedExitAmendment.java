package com.trading.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.trading.api.ResilientBrokerClient;
import com.trading.persistence.TradeDatabase;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.UUID;

/** Requests one limit-price amendment to the two exits of the lot's original filled BUY bracket. */
final class ProtectedExitAmendment {
    private static final Duration MAX_QUOTE_AGE = Duration.ofSeconds(2);

    private ProtectedExitAmendment() {}

    static void request(ResilientBrokerClient client, TradeDatabase database, String broker,
                        String symbol, double qty, JsonNode orders) {
        var lots = database.openReconciliationLots(broker).stream().filter(l -> symbol.equals(l.symbol())).toList();
        require(lots.size() == 1, "No unique open lot");
        var lot = lots.getFirst();
        require(lot.entryClientId() != null && !lot.entryClientId().isBlank() && lot.alreadySold() == 0
                && lot.exitClientId() == null && qty > 0 && Double.isFinite(qty)
                && qty == lot.quantity(), "Position or lot identity changed");
        if (database.getExitAmendment(lot.id()) != null) {
            throw new IllegalStateException("Prior exit amendment awaits fill reconciliation");
        }
        var entry = client.getOrderByClientOrderId(lot.entryClientId());
        require(lot.entryClientId().equals(entry.path("client_order_id").textValue()), "Entry identity changed");
        String parentId = id(entry);
        var parent = client.getOrderById(parentId);
        require(parentId.equals(id(parent)) && lot.entryClientId().equals(parent.path("client_order_id").textValue())
                && symbol.equals(parent.path("symbol").textValue()) && "buy".equals(parent.path("side").textValue())
                && "bracket".equals(parent.path("order_class").textValue()) && "filled".equals(parent.path("status").textValue())
                && value(parent,"filled_qty").compareTo(BigDecimal.valueOf(qty)) == 0, "Unknown parent bracket");

        var legs = parent.path("legs");
        require(legs.isArray() && legs.size() == 2 && orders != null && orders.isArray() && orders.size() == 2,
                "Expected exactly two active broker legs");
        var visible = new HashSet<String>();
        for (var order : orders) {
            require(working(order, symbol, qty) && visible.add(id(order)), "Conflicting open orders");
        }
        JsonNode target = null, stop = null;
        for (var leg : legs) {
            require(working(leg, symbol, qty) && visible.remove(id(leg)), "Order not linked to working bracket");
            if ("limit".equals(leg.path("type").textValue())) target = leg;
            if ("stop".equals(leg.path("type").textValue())) stop = leg;
        }
        require(target != null && stop != null, "Expected a limit and a stop-market leg");
        var positions = client.getPositions();
        require(positions != null && positions.stream().filter(p -> symbol.equals(p.symbol())).count() == 1
                && positions.stream().anyMatch(p -> symbol.equals(p.symbol()) && p.quantity() == qty),
                "Broker position changed");
        var quote = client.latestExitQuote(symbol);
        require(symbol.equals(quote.path("symbol").textValue()), "Wrong quote symbol");
        var limit = targetPrice(quote.path("quote"), value(stop,"stop_price"), value(target,"limit_price"), Instant.now());
        String clientId = "atp_am_" + UUID.randomUUID().toString().replace("-", "");
        String tpId = id(target);
        var intent = new TradeDatabase.ExitAmendment(lot.id(), parentId, tpId, id(stop), clientId, null);
        require(database.claimExitAmendment(intent, broker, symbol, lot.entryClientId(), limit.toPlainString()),
                "Another exit owns the lot");
        var deadline = Instant.parse(quote.path("quote").path("t").asText()).plus(MAX_QUOTE_AGE);
        var replacement = client.amendExitLimit(tpId, clientId, limit, deadline);
        String replacementId = id(replacement);
        require(!replacementId.equals(tpId) && tpId.equals(replacement.path("replaces").textValue())
                && clientId.equals(replacement.path("client_order_id").textValue())
                && symbol.equals(replacement.path("symbol").textValue())
                && "sell".equals(replacement.path("side").textValue())
                && "limit".equals(replacement.path("type").textValue())
                && value(replacement,"qty").compareTo(BigDecimal.valueOf(qty)) == 0
                && value(replacement,"limit_price").compareTo(limit) == 0, "Amendment acknowledgement uncertain");
        database.acknowledgeExitAmendment(lot.id(), clientId, replacementId);
    }

    static BigDecimal targetPrice(JsonNode quote, BigDecimal stop, BigDecimal oldLimit, Instant now) {
        var age = Duration.between(Instant.parse(quote.path("t").asText()), now);
        require(!age.isNegative() && age.compareTo(MAX_QUOTE_AGE) < 0, "Stale exit quote");
        var bid = value(quote,"bp");
        require(bid.signum() > 0 && value(quote,"ap").compareTo(bid) >= 0
                && value(quote,"bs").signum() > 0 && value(quote,"as").signum() > 0, "Invalid exit quote");
        var limit = bid.setScale(bid.compareTo(BigDecimal.ONE) < 0 ? 4 : 2, RoundingMode.DOWN);
        require(stop.signum() > 0 && limit.subtract(stop).compareTo(new BigDecimal("0.01")) >= 0
                && limit.compareTo(oldLimit) < 0, "No admissible lower limit above the existing stop");
        return limit;
    }

    private static boolean working(JsonNode order, String symbol, double qty) {
        return symbol.equals(order.path("symbol").textValue()) && "sell".equals(order.path("side").textValue())
                && "new".equals(order.path("status").textValue())
                && value(order,"qty").compareTo(BigDecimal.valueOf(qty)) == 0
                && value(order,"filled_qty").signum() == 0;
    }

    private static String id(JsonNode order) {
        String id = order == null ? null : order.path("id").textValue();
        require(id != null && id.matches("[A-Za-z0-9-]{1,64}"), "Missing broker order ID");
        return id;
    }

    private static BigDecimal value(JsonNode row, String field) {
        return new BigDecimal(row.path(field).asText(""));
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException(reason);
    }
}
