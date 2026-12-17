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
            if (lot.observedTargetId() != null) return Optional.empty();
            var order = broker.getOrderByClientOrderId(lot.exitClientId());
            if (!identified(order, lot.exitClientId())) return Optional.empty();
            return fill(order, lot, now);
        }
        if (lot.entryClientId() == null) return Optional.empty();
        return bracketFill(broker, lot, now, lot.entryClientId(), false);
    }

    static Optional<Fill> legacyBracketFill(ResilientBrokerClient broker, ReconciliationLot lot, Instant now,
            com.trading.persistence.TradeDatabase.BrokerEntryIntent intent) {
        if (lot.entryClientId() != null || lot.exitClientId() != null || lot.alreadySold() != 0
                || !Double.isFinite(lot.quantity()) || lot.quantity() <= 0
                || !Double.isFinite(lot.price()) || lot.price() <= 0
                || intent == null || !"alpaca".equals(intent.broker()) || !lot.symbol().equals(intent.symbol())
                || !"ACKNOWLEDGED".equals(intent.state()) || lot.quantity() != intent.intendedQty()
                || intent.clientOrderId() == null || !intent.clientOrderId().startsWith("atp_")
                || !intent.clientOrderId().matches("[A-Za-z0-9_-]{1,48}")) return Optional.empty();
        return bracketFill(broker, lot, now, intent.clientOrderId(), true);
    }

    private static Optional<Fill> bracketFill(ResilientBrokerClient broker, ReconciliationLot lot, Instant now,
            String entryId, boolean verifyLegacyEntry) {
        var parent = filledBracketParent(broker, lot, entryId);
        if (parent == null) return Optional.empty();
        if (verifyLegacyEntry) {
            try {
                Instant filledAt = Instant.parse(parent.path("filled_at").asText());
                if (filledAt.isAfter(lot.entryTime()) || filledAt.isBefore(lot.entryTime().minusSeconds(60))
                        || !quantityMatches(parent, "filled_avg_price", lot.price())) return Optional.empty();
            } catch (java.time.DateTimeException invalid) {
                return Optional.empty();
            }
        }
        var legs = parent.path("legs");
        if (!legs.isArray() || legs.size() != 2
                || legs.get(0).path("id").equals(legs.get(1).path("id"))
                || !legs.get(0).path("replaces").asText("").isBlank()
                || !legs.get(1).path("replaces").asText("").isBlank()) return Optional.empty();
        if (verifyLegacyEntry) {
            var first = legs.get(0).path("type").asText();
            var second = legs.get(1).path("type").asText();
            if (!(first.equals("limit") && second.equals("stop")
                    || first.equals("stop") && second.equals("limit"))) return Optional.empty();
            if (legs.get(0).path("id").equals(parent.path("id"))
                    || legs.get(1).path("id").equals(parent.path("id"))) return Optional.empty();
        }
        return reconcileTerminalPair(legs.get(0), legs.get(1), lot, now);
    }

    record PartialTakeProfit(String orderId, double quantity, double averagePrice, boolean stopConfirmed) {}

    static Optional<PartialTakeProfit> partialTakeProfit(ResilientBrokerClient broker, ReconciliationLot lot,
                                                         double remainingQuantity) {
        if (lot.entryClientId() == null || lot.exitClientId() != null || lot.alreadySold() != 0
                || !Double.isFinite(lot.quantity()) || !Double.isFinite(remainingQuantity)
                || remainingQuantity <= 0 || remainingQuantity >= lot.quantity()) return Optional.empty();
        var parent = filledBracketParent(broker, lot, lot.entryClientId());
        if (parent == null) return Optional.empty();
        var legs = parent.path("legs");
        if (!legs.isArray() || legs.size() != 2) return Optional.empty();
        var limit = "limit".equals(legs.get(0).path("type").asText()) ? legs.get(0) : legs.get(1);
        var stop = limit == legs.get(0) ? legs.get(1) : legs.get(0);
        String limitId = limit.path("id").asText("");
        String stopId = stop.path("id").asText("");
        if (limitId.isBlank() || limitId.equals(stopId) || limitId.equals(parent.path("id").asText())
                || !expectedLeg(limit, lot, limitId, "limit") || !isOriginalLeg(limit)
                || !"partially_filled".equals(limit.path("status").asText())
                || !quantityMatches(limit, "qty", lot.quantity())) return Optional.empty();
        boolean stopConfirmed = !stopId.isBlank() && !stopId.equals(parent.path("id").asText())
                && expectedLeg(stop, lot, stopId, "stop") && isOriginalLeg(stop)
                && "new".equals(stop.path("status").asText())
                && quantityMatches(stop, "qty", remainingQuantity) && quantityMatches(stop, "filled_qty", 0)
                && isPositivePrice(stop.path("stop_price"));
        try {
            var filled = new BigDecimal(limit.path("filled_qty").asText());
            var positionDelta = BigDecimal.valueOf(lot.quantity()).subtract(BigDecimal.valueOf(remainingQuantity));
            double average = new BigDecimal(limit.path("filled_avg_price").asText()).doubleValue();
            if (filled.compareTo(positionDelta) != 0 || !Double.isFinite(average) || average <= 0) {
                return Optional.empty();
            }
            return Optional.of(new PartialTakeProfit(limitId, filled.doubleValue(), average, stopConfirmed));
        } catch (NumberFormatException invalid) {
            return Optional.empty();
        }
    }

    private static boolean isPositivePrice(JsonNode price) {
        try {
            double parsed = new BigDecimal(price.asText()).doubleValue();
            return Double.isFinite(parsed) && parsed > 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static boolean isOriginalLeg(JsonNode order) {
        return order.path("replaces").asText("").isBlank() && order.path("replaced_by").asText("").isBlank();
    }

    static JsonNode filledBracketParent(ResilientBrokerClient broker, ReconciliationLot lot, String entryId) {
        var entry = broker.getOrderByClientOrderId(entryId);
        if (!identified(entry, entryId)) return null;
        var parent = broker.getOrderById(entry.path("id").asText());
        if (!identified(parent, entryId) || !entry.path("id").equals(parent.path("id"))
                || !"bracket".equals(parent.path("order_class").asText()) || !"buy".equals(parent.path("side").asText())
                || !"filled".equals(parent.path("status").asText()) || !lot.symbol().equals(parent.path("symbol").asText())
                || !quantityMatches(parent, "qty", lot.quantity()) || !quantityMatches(parent, "filled_qty", lot.quantity())) return null;
        return parent;
    }

    private static Optional<Fill> reconcileTerminalPair(JsonNode limit, JsonNode stop, ReconciliationLot lot, Instant now) {
        var first = terminalLeg(limit, lot, now);
        var second = terminalLeg(stop, lot, now);
        if (first.isEmpty() || second.isEmpty()) return Optional.empty();
        var left = first.get();
        var right = second.get();
        if (lot.observedTargetId() != null) {
            TerminalLeg observed;
            if (lot.observedTargetId().equals(limit.path("id").textValue())) {
                observed = left;
            } else if (lot.observedTargetId().equals(stop.path("id").textValue())) {
                observed = right;
            } else {
                return Optional.empty();
            }
            var checkpointSize = BigDecimal.valueOf(lot.observedTargetQty());
            int volumeDelta = observed.quantity().compareTo(checkpointSize);
            int proceedsDelta = observed.proceeds().compareTo(
                    checkpointSize.multiply(BigDecimal.valueOf(lot.observedTargetPrice())));
            if (volumeDelta < 0 || proceedsDelta != volumeDelta) return Optional.empty();
        }
        var total = left.quantity().add(right.quantity());
        if (total.compareTo(BigDecimal.valueOf(lot.quantity())) != 0
                || (left.completedAt() == null && right.completedAt() == null)) return Optional.empty();
        var time = left.completedAt();
        if (time == null || (right.completedAt() != null && right.completedAt().isAfter(time))) {
            time = right.completedAt();
        }
        double price = left.proceeds().add(right.proceeds())
                .divide(total, java.math.MathContext.DECIMAL128).doubleValue();
        return Double.isFinite(price) && price > 0 ? Optional.of(new Fill(time, price)) : Optional.empty();
    }

    private record TerminalLeg(BigDecimal quantity, BigDecimal proceeds, Instant completedAt) {}

    private static Optional<TerminalLeg> terminalLeg(JsonNode order, ReconciliationLot lot, Instant now) {
        if (order.path("id").asText("").isBlank() || !lot.symbol().equals(order.path("symbol").asText())
                || !"sell".equals(order.path("side").asText())
                || !order.path("replaced_by").asText("").isBlank()) return Optional.empty();
        if (terminalZero(order)) return Optional.of(new TerminalLeg(BigDecimal.ZERO, BigDecimal.ZERO, null));
        try {
            String status = order.path("status").asText();
            boolean completed = "filled".equals(status);
            if (!completed && !"canceled".equals(status)) return Optional.empty();
            var quantity = new BigDecimal(order.path("qty").asText());
            var filled = new BigDecimal(order.path("filled_qty").asText());
            var price = new BigDecimal(order.path("filled_avg_price").asText());
            int fillVsRequested = filled.compareTo(quantity);
            if (filled.signum() <= 0 || price.signum() <= 0
                    || (completed ? fillVsRequested != 0 : fillVsRequested >= 0)
                    || quantity.compareTo(BigDecimal.valueOf(lot.quantity())) > 0) return Optional.empty();
            Instant time = Instant.parse(order.path(completed ? "filled_at" : "canceled_at").asText());
            if (time.isBefore(lot.entryTime()) || time.isAfter(now)) return Optional.empty();
            return Optional.of(new TerminalLeg(filled, filled.multiply(price), completed ? time : null));
        } catch (java.time.DateTimeException | NumberFormatException invalid) {
            return Optional.empty();
        }
    }

    /** Checkpoint a cumulative native fill on the exact current limit successor. */
    static Optional<PartialTakeProfit> amendedPartialTakeProfit(ResilientBrokerClient broker,
            ReconciliationLot lot, double remainingQuantity, com.trading.persistence.TradeDatabase.ExitAmendment amendment) {
        if (!Double.isFinite(remainingQuantity) || remainingQuantity <= 0 || remainingQuantity >= lot.quantity()) {
            return Optional.empty();
        }
        try {
            var verified = ProtectedExitAmendment.verifyAmendment(broker, lot, amendment);
            var target = verified.target();
            var stop = verified.stop();
            // A canceled partially filled target is evidence too, but never
            // permission for a residual SELL. Keep the journal and require the
            // linked stop to cover the exact remaining quantity.
            String status = target.path("status").asText();
            if (!"partially_filled".equals(status) && !"canceled".equals(status)) return Optional.empty();
            var filled = new BigDecimal(target.path("filled_qty").asText());
            var delta = BigDecimal.valueOf(lot.quantity()).subtract(BigDecimal.valueOf(remainingQuantity));
            double average = new BigDecimal(target.path("filled_avg_price").asText()).doubleValue();
            if (filled.compareTo(delta) != 0 || !Double.isFinite(average) || average <= 0) return Optional.empty();
            String targetId = target.path("id").textValue();
            if (lot.observedTargetId() != null && !lot.observedTargetId().equals(targetId)) return Optional.empty();
            boolean stopConfirmed = "new".equals(stop.path("status").asText())
                    && quantityMatches(stop, "qty", remainingQuantity) && quantityMatches(stop, "filled_qty", 0)
                    && isPositivePrice(stop.path("stop_price"));
            return Optional.of(new PartialTakeProfit(targetId, filled.doubleValue(), average, stopConfirmed));
        } catch (RuntimeException unknown) {
            return Optional.empty();
        }
    }

    /** The caller has verified the position is flat and the symbol has no open orders. */
    static Optional<Fill> amendedFill(ResilientBrokerClient broker, ReconciliationLot lot, Instant now,
                                      com.trading.persistence.TradeDatabase.ExitAmendment amendment) {
        try {
            var verified = ProtectedExitAmendment.verifyAmendment(broker, lot, amendment);
            return reconcileTerminalPair(verified.target(), verified.stop(), lot, now);
        } catch (RuntimeException unknown) {
            return Optional.empty();
        }
    }

    /** Legacy single-hop API: retained for older callers/tests; use the durable record overload. */
    static Optional<Fill> amendedFill(ResilientBrokerClient broker, ReconciliationLot lot, Instant now,
                                     String oldId, String stopId, String clientId, String replacementId) {
        if (lot.exitClientId() != null || lot.alreadySold() != 0 || !Double.isFinite(lot.quantity())
                || lot.quantity() <= 0 || oldId == null || oldId.isBlank() || stopId == null
                || stopId.isBlank() || oldId.equals(stopId) || clientId == null || clientId.isBlank()) {
            return Optional.empty();
        }
        var old = broker.getOrderById(oldId);
        var stop = broker.getOrderById(stopId);
        if (!expectedLeg(old, lot, oldId, "limit") || !quantityMatches(old, "qty", lot.quantity())
                || !expectedLeg(stop, lot, stopId, "stop")
                || !stop.path("replaces").asText("").isBlank()
                || !stop.path("replaced_by").asText("").isBlank()) return Optional.empty();
        var limit = old;
        if ("replaced".equals(old.path("status").asText())) {
            String successor = old.path("replaced_by").asText("");
            if (successor.isBlank() || successor.equals(oldId) || successor.equals(stopId)
                    || (replacementId != null && !replacementId.equals(successor))
                    || !quantityMatches(old, "filled_qty", 0)) return Optional.empty();
            limit = broker.getOrderById(successor);
            if (!expectedLeg(limit, lot, successor, "limit") || !quantityMatches(limit, "qty", lot.quantity())
                    || !identified(limit, clientId)
                    || !oldId.equals(limit.path("replaces").asText())) return Optional.empty();
        } else if (replacementId != null) {
            return Optional.empty();
        }
        return reconcileTerminalPair(limit, stop, lot, now);
    }

    private static boolean terminalZero(JsonNode order) {
        return ResilientBrokerClient.isConfirmedNoFillCancellation(order) && quantityMatches(order, "filled_qty", 0);
    }

    private static boolean expectedLeg(JsonNode leg, ReconciliationLot lot, String brokerId, String type) {
        return leg != null && brokerId.equals(leg.path("id").textValue())
                && type.equals(leg.path("type").textValue()) && "sell".equals(leg.path("side").textValue())
                && lot.symbol().equals(leg.path("symbol").textValue());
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
