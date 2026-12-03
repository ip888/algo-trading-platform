package com.trading.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.trading.api.ResilientBrokerClient;
import com.trading.persistence.TradeDatabase.ReconciliationLot;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

final class FlatExitReconciliation {
    record Fill(Instant time, double price) {}

    private FlatExitReconciliation() {}

    static Optional<Fill> linkedFill(ResilientBrokerClient broker, ReconciliationLot lot, Instant now) {
        if (lot.alreadySold() != 0 || !Double.isFinite(lot.quantity()) || lot.quantity() <= 0
                || !Double.isFinite(lot.price()) || lot.price() <= 0) return Optional.empty();
        if (lot.exitClientId() != null) {
            var order = broker.getOrderByClientOrderId(lot.exitClientId());
            if (!identified(order, lot.exitClientId())) return Optional.empty();
            return fill(order, lot, now);
        }
        if (lot.entryClientId() == null) return Optional.empty();
        var entry = broker.getOrderByClientOrderId(lot.entryClientId());
        if (!identified(entry, lot.entryClientId())) return Optional.empty();
        var parent = broker.getOrderById(entry.path("id").asText());
        if (!identified(parent, lot.entryClientId()) || !entry.path("id").equals(parent.path("id"))
                || !"bracket".equals(parent.path("order_class").asText()) || !"buy".equals(parent.path("side").asText())
                || !"filled".equals(parent.path("status").asText()) || !lot.symbol().equals(parent.path("symbol").asText())
                || !quantityMatches(parent, "qty", lot.quantity()) || !quantityMatches(parent, "filled_qty", lot.quantity())) return Optional.empty();
        var legs = parent.path("legs");
        if (!legs.isArray() || legs.size() != 2
                || legs.get(0).path("id").equals(legs.get(1).path("id"))) return Optional.empty();
        Fill result = null;
        for (var leg : legs) {
            if (!lot.symbol().equals(leg.path("symbol").asText()) || !"sell".equals(leg.path("side").asText())
                    || leg.path("id").asText("").isBlank()) return Optional.empty();
            if (ResilientBrokerClient.isConfirmedNoFillCancellation(leg) && quantityMatches(leg, "filled_qty", 0)) continue;
            var candidate = fill(leg, lot, now);
            if (candidate.isEmpty() || result != null) return Optional.empty();
            result = candidate.get();
        }
        return Optional.ofNullable(result);
    }

    /** The caller has verified the position is flat and the symbol has no open orders. */
    static Optional<Fill> amendedFill(ResilientBrokerClient broker, ReconciliationLot lot, Instant now,
                                     String oldId, String stopId, String clientId, String replacementId) {
        if (lot.exitClientId() != null || lot.alreadySold() != 0 || !Double.isFinite(lot.quantity())
                || lot.quantity() <= 0 || oldId == null || oldId.isBlank() || stopId == null
                || stopId.isBlank() || oldId.equals(stopId) || clientId == null || clientId.isBlank()) {
            return Optional.empty();
        }
        var old = broker.getOrderById(oldId);
        var stop = broker.getOrderById(stopId);
        if (!expectedLeg(old, lot, oldId, "limit") || !expectedLeg(stop, lot, stopId, "stop")
                || !stop.path("replaced_by").asText("").isBlank()) return Optional.empty();
        var limit = old;
        if ("replaced".equals(old.path("status").asText())) {
            String successor = old.path("replaced_by").asText("");
            if (successor.isBlank() || successor.equals(oldId) || successor.equals(stopId)
                    || (replacementId != null && !replacementId.equals(successor))
                    || !quantityMatches(old, "filled_qty", 0)) return Optional.empty();
            limit = broker.getOrderById(successor);
            if (!expectedLeg(limit, lot, successor, "limit") || !identified(limit, clientId)
                    || !oldId.equals(limit.path("replaces").asText())) return Optional.empty();
        } else if (replacementId != null) {
            return Optional.empty();
        }
        if (!limit.path("replaced_by").asText("").isBlank()) return Optional.empty();
        if (terminalZero(stop)) return fill(limit, lot, now);
        if (terminalZero(limit)) return fill(stop, lot, now);
        return Optional.empty();
    }

    private static boolean terminalZero(JsonNode order) {
        return ResilientBrokerClient.isConfirmedNoFillCancellation(order) && quantityMatches(order, "filled_qty", 0);
    }

    private static boolean expectedLeg(JsonNode leg, ReconciliationLot lot, String brokerId, String type) {
        return leg != null && brokerId.equals(leg.path("id").textValue())
                && type.equals(leg.path("type").textValue()) && "sell".equals(leg.path("side").textValue())
                && lot.symbol().equals(leg.path("symbol").textValue()) && quantityMatches(leg, "qty", lot.quantity());
    }

    private static boolean identified(JsonNode order, String clientId) {
        return order != null && order.isObject() && !clientId.isBlank()
                && clientId.equals(order.path("client_order_id").asText()) && !order.path("id").asText("").isBlank();
    }

    private static boolean quantityMatches(JsonNode order, String field, double quantity) {
        try {
            return new BigDecimal(order.path(field).asText()).compareTo(BigDecimal.valueOf(quantity)) == 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static Optional<Fill> fill(JsonNode order, ReconciliationLot lot, Instant now) {
        if (!lot.symbol().equals(order.path("symbol").asText()) || !"sell".equals(order.path("side").asText())
                || !"filled".equals(order.path("status").asText()) || !quantityMatches(order, "qty", lot.quantity())
                || !quantityMatches(order, "filled_qty", lot.quantity()))
            return Optional.empty();
        try {
            Instant time = Instant.parse(order.path("filled_at").asText());
            double price = new BigDecimal(order.path("filled_avg_price").asText()).doubleValue();
            if (time.isBefore(lot.entryTime()) || time.isAfter(now) || !Double.isFinite(price) || price <= 0)
                return Optional.empty();
            return Optional.of(new Fill(time, price));
        } catch (java.time.DateTimeException | NumberFormatException invalid) {
            return Optional.empty();
        }
    }
}
