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
    private ProtectedExitAmendment() {}

    static void request(ResilientBrokerClient client, TradeDatabase database, String broker,
                        String symbol, double qty, JsonNode orders) {
        request(client, database, broker, symbol, qty, orders, null);
    }

    enum ProfitTargetOutcome { NATIVE_TARGET_WORKING, WAITING_FOR_EXECUTABLE_PRICE, AMENDMENT_PENDING, AMENDMENT_ACKNOWLEDGED }

    /** Optional exchange close deadline, rechecked after reads and durable claim. */
    static void request(ResilientBrokerClient client, TradeDatabase database, String broker,
                        String symbol, double qty, JsonNode orders, Instant notAfter) {
        requestInternal(client, database, broker, symbol, qty, orders, notAfter, null);
    }

    /** Observation only: a matching limit does not prove bracket linkage, protection or fill. */
    enum NativeTargetObservation { TARGET_AT_OR_BELOW_STRATEGY, TARGET_ABOVE_STRATEGY, UNKNOWN_OR_PARTIAL }

    static NativeTargetObservation observeProfitTarget(JsonNode orders, String symbol, double qty, BigDecimal minimumPrice) {
        try {
            if (orders == null || !orders.isArray() || orders.size() != 2 || !Double.isFinite(qty)
                    || qty <= 0 || minimumPrice == null || minimumPrice.signum() <= 0) {
                return NativeTargetObservation.UNKNOWN_OR_PARTIAL;
            }
            JsonNode target = null, stop = null;
            var ids = new HashSet<String>();
            for (var order : orders) {
                if (!working(order, symbol, qty) || !ids.add(id(order))) return NativeTargetObservation.UNKNOWN_OR_PARTIAL;
                if ("limit".equals(order.path("type").textValue())) target = order;
                if ("stop".equals(order.path("type").textValue())) stop = order;
            }
            if (target == null || stop == null || value(stop, "stop_price").signum() <= 0
                    || value(target, "limit_price").compareTo(value(stop, "stop_price")) <= 0) {
                return NativeTargetObservation.UNKNOWN_OR_PARTIAL;
            }
            return value(target, "limit_price").compareTo(minimumPrice) <= 0
                    ? NativeTargetObservation.TARGET_AT_OR_BELOW_STRATEGY : NativeTargetObservation.TARGET_ABOVE_STRATEGY;
        } catch (RuntimeException invalid) {
            return NativeTargetObservation.UNKNOWN_OR_PARTIAL;
        }
    }

    /** Software TP must never lower the native limit below its strategy floor. */
    static ProfitTargetOutcome requestProfitTarget(ResilientBrokerClient client, TradeDatabase database,
                                                  String broker, String symbol, double qty, JsonNode orders,
                                                  Instant notAfter, BigDecimal minimumPrice) {
        require(notAfter != null && minimumPrice != null && minimumPrice.signum() > 0,
                "Profit exit requires market deadline and positive minimum price");
        return requestInternal(client, database, broker, symbol, qty, orders, notAfter, minimumPrice);
    }

    private static ProfitTargetOutcome requestInternal(ResilientBrokerClient client, TradeDatabase database,
                                                        String broker, String symbol, double qty, JsonNode orders,
                                                        Instant notAfter, BigDecimal minimumPrice) {
        require(notAfter == null || Instant.now().isBefore(notAfter), "Exit deadline elapsed");
        var lots = database.openReconciliationLots(broker).stream().filter(l -> symbol.equals(l.symbol())).toList();
        require(lots.size() == 1, "No unique open lot");
        var lot = lots.getFirst();
        require(lot.entryClientId() != null && !lot.entryClientId().isBlank() && lot.alreadySold() == 0
                && lot.exitClientId() == null && qty > 0 && Double.isFinite(qty)
                && qty == lot.quantity(), "Position or lot identity changed");
        if (database.getExitAmendment(lot.id()) != null) {
            if (minimumPrice != null) return ProfitTargetOutcome.AMENDMENT_PENDING;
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
                && positions.stream().anyMatch(p -> symbol.equals(p.symbol()) && p.isConfirmedLong() && p.quantity() == qty),
                "Broker position changed");
        var quote = client.latestExitQuote(symbol);
        require(symbol.equals(quote.path("symbol").textValue()), "Wrong quote symbol");
        var oldLimit = value(target, "limit_price");
        var stopPrice = value(stop, "stop_price");
        require(stopPrice.signum() > 0 && oldLimit.compareTo(stopPrice) > 0, "Invalid native bracket prices");
        final BigDecimal limit;
        if (minimumPrice == null) {
            limit = targetPrice(quote.path("quote"), stopPrice, oldLimit, Instant.now());
        } else {
            var executable = freshBidLimit(quote.path("quote"), Instant.now());
            if (oldLimit.compareTo(minimumPrice) <= 0 || executable.compareTo(oldLimit) >= 0) {
                return ProfitTargetOutcome.NATIVE_TARGET_WORKING;
            }
            if (executable.compareTo(minimumPrice) < 0
                    || executable.subtract(stopPrice).compareTo(new BigDecimal("0.01")) < 0) {
                return ProfitTargetOutcome.WAITING_FOR_EXECUTABLE_PRICE;
            }
            limit = executable;
        }
        String clientId = "atp_am_" + UUID.randomUUID().toString().replace("-", "");
        String tpId = id(target);
        var intent = new TradeDatabase.ExitAmendment(lot.id(), parentId, tpId, id(stop), clientId, null,
                limit.toPlainString());
        require(notAfter == null || Instant.now().isBefore(notAfter), "Exit deadline elapsed before claim");
        require(database.claimExitAmendment(intent, broker, symbol, lot.entryClientId(), intent.targetPrice()),
                "Another exit owns the lot");
        JsonNode replacement;
        try {
            replacement = notAfter == null ? client.amendExitLimit(tpId, clientId, limit)
                    : client.amendExitLimitBefore(tpId, clientId, limit, notAfter);
        } catch (ResilientBrokerClient.MutationDeadlineElapsed notSubmitted) {
            // Only the adapter's typed pre-delegate deadline exception proves no
            // PATCH left this process. A timeout or any other error is ambiguous.
            // Do not delete any changed row or remove the urgent-exit incident.
            try {
                if (!database.releaseKnownUnsubmittedAmendment(intent, lot, broker, symbol)) {
                    notSubmitted.addSuppressed(new IllegalStateException("Unsubmitted amendment ownership changed"));
                }
            } catch (RuntimeException cleanupFailure) {
                notSubmitted.addSuppressed(cleanupFailure);
            }
            throw notSubmitted;
        }
        String replacementId = id(replacement);
        require(!replacementId.equals(tpId) && tpId.equals(replacement.path("replaces").textValue())
                && clientId.equals(replacement.path("client_order_id").textValue())
                && symbol.equals(replacement.path("symbol").textValue())
                && "sell".equals(replacement.path("side").textValue())
                && "limit".equals(replacement.path("type").textValue())
                && value(replacement,"qty").compareTo(BigDecimal.valueOf(qty)) == 0
                && value(replacement,"limit_price").compareTo(limit) == 0, "Amendment acknowledgement uncertain");
        database.acknowledgeExitAmendment(lot.id(), clientId, replacementId);
        return ProfitTargetOutcome.AMENDMENT_ACKNOWLEDGED;
    }

    /**
     * Recover a stranded, still-held full lot only when all linked SELLs have
     * provably ended without executing any shares. Absence of an open order
     * or an API reply is NOT terminal evidence. No broker mutation is performed.
     *
     * A working/partial/unknown amendment remains the exclusive owner of this
     * lot. In particular, a timed-out PATCH with no identifiable successor
     * cannot be unlocked, nor can a live protective stop be removed here.
     */
    static boolean recoverTerminalNoFill(ResilientBrokerClient client, TradeDatabase database,
                                         String broker, String symbol, double qty) {
        if (!Double.isFinite(qty) || qty <= 0) return false;
        try {
            var lots = database.openReconciliationLots(broker).stream()
                    .filter(l -> symbol.equals(l.symbol())).toList();
            if (lots.size() != 1) return false;
            var lot = lots.getFirst();
            if (lot.entryClientId() == null || lot.entryClientId().isBlank()
                    || lot.exitClientId() != null || lot.alreadySold() != 0
                    || lot.observedTargetId() != null || lot.observedTargetQty() != 0
                    || lot.quantity() != qty) return false;
            var amendment = database.getExitAmendment(lot.id());
            if (amendment == null) return false;
            var requestedPrice = new BigDecimal(amendment.targetPrice());
            require(requestedPrice.signum() > 0, "Invalid persisted amendment price");
            require(sameLong(client, symbol, qty) && noOpenOrders(client, symbol),
                    "Position or working-order inventory changed");
            var entry = client.getOrderByClientOrderId(lot.entryClientId());
            var parent = client.getOrderById(amendment.parentId());
            require(amendment.parentId().equals(id(entry)) && amendment.parentId().equals(id(parent))
                    && lot.entryClientId().equals(entry.path("client_order_id").textValue())
                    && lot.entryClientId().equals(parent.path("client_order_id").textValue())
                    && symbol.equals(parent.path("symbol").textValue())
                    && "buy".equals(parent.path("side").textValue())
                    && "bracket".equals(parent.path("order_class").textValue())
                    && "filled".equals(parent.path("status").textValue())
                    && value(parent, "qty").compareTo(BigDecimal.valueOf(qty)) == 0
                    && value(parent, "filled_qty").compareTo(BigDecimal.valueOf(qty)) == 0,
                    "Unknown parent bracket");

            var old = client.getOrderById(amendment.takeProfitId());
            var stop = client.getOrderById(amendment.stopId());
            require(exactLeg(old, amendment.takeProfitId(), symbol, "limit", qty)
                    && exactLeg(stop, amendment.stopId(), symbol, "stop", qty)
                    && !amendment.takeProfitId().equals(amendment.stopId())
                    && !amendment.parentId().equals(amendment.takeProfitId())
                    && !amendment.parentId().equals(amendment.stopId())
                    && old.path("replaces").asText("").isBlank()
                    && stop.path("replaces").asText("").isBlank()
                    && terminalZero(stop),
                    "Original protective legs not reconciled");

            // A missing client-id lookup is ambiguous (including timeout before
            // acknowledgement); never guess that the PATCH was not accepted.
            var successor = client.getOrderByClientOrderId(amendment.clientId());
            String successorId = id(successor);
            var replacement = client.getOrderById(successorId);
            require(!successorId.equals(amendment.takeProfitId())
                    && !successorId.equals(amendment.stopId())
                    && !successorId.equals(amendment.parentId())
                    && (amendment.replacementId() == null || successorId.equals(amendment.replacementId()))
                    && amendment.clientId().equals(successor.path("client_order_id").textValue())
                    && exactLeg(replacement, successorId, symbol, "limit", qty)
                    && amendment.clientId().equals(replacement.path("client_order_id").textValue())
                    && amendment.takeProfitId().equals(replacement.path("replaces").textValue())
                    && value(replacement, "limit_price").compareTo(requestedPrice) == 0
                    && terminalZero(replacement), "Replacement terminal no-fill evidence unavailable");

            boolean replaced = "replaced".equals(old.path("status").textValue());
            if (replaced) {
                require(successorId.equals(old.path("replaced_by").textValue())
                        && value(old, "filled_qty").signum() == 0, "Original target replacement chain uncertain");
            } else {
                // A rejected PATCH may leave the original target intact. It is
                // safe to unlock only if that original target later became
                // terminal zero too, and no successful replacement is recorded.
                require(amendment.replacementId() == null && terminalZero(old)
                        && "rejected".equals(replacement.path("status").textValue()),
                        "Original target terminal no-fill evidence unavailable");
            }
            var legs = parent.path("legs");
            require(legs.isArray() && legs.size() == 2, "Parent bracket legs unavailable");
            var expectedIds = new HashSet<String>();
            expectedIds.add(amendment.stopId());
            expectedIds.add(amendment.takeProfitId());
            if (replaced && (successorId.equals(legs.get(0).path("id").textValue())
                    || successorId.equals(legs.get(1).path("id").textValue()))) {
                expectedIds.remove(amendment.takeProfitId());
                expectedIds.add(successorId);
            }
            for (var leg : legs) require(expectedIds.remove(id(leg)), "Parent bracket identity changed");
            require(expectedIds.isEmpty() && noOpenOrders(client, symbol) && sameLong(client, symbol, qty)
                    && noOpenOrders(client, symbol), "Position or working-order inventory changed during reconciliation");
            // The urgent incident stays in place. A subsequent exit follows
            // the ordinary fresh-quantity/empty-book/durable SELL path.
            return database.releaseTerminalNoFillAmendment(amendment, lot, broker, symbol);
        } catch (RuntimeException unavailable) {
            // No caller may infer order termination from missing or invalid data.
            return false;
        }
    }

    private static boolean sameLong(ResilientBrokerClient client, String symbol, double qty) {
        var positions = client.getPositions();
        if (positions == null) return false;
        var matching = positions.stream().filter(p -> symbol.equalsIgnoreCase(p.symbol())).toList();
        return matching.size() == 1 && matching.getFirst().isConfirmedLong()
                && matching.getFirst().quantity() == qty;
    }

    private static boolean noOpenOrders(ResilientBrokerClient client, String symbol) {
        var orders = client.getOpenOrders(symbol);
        return orders != null && orders.isArray() && orders.isEmpty();
    }

    private static boolean exactLeg(JsonNode leg, String expectedId, String symbol, String type, double qty) {
        return expectedId.equals(id(leg)) && symbol.equals(leg.path("symbol").textValue())
                && "sell".equals(leg.path("side").textValue()) && type.equals(leg.path("type").textValue())
                && value(leg, "qty").compareTo(BigDecimal.valueOf(qty)) == 0;
    }

    private static boolean terminalZero(JsonNode leg) {
        return ResilientBrokerClient.isConfirmedNoFillCancellation(leg)
                && value(leg, "filled_qty").signum() == 0
                && leg.path("replaced_by").asText("").isBlank();
    }

    static BigDecimal targetPrice(JsonNode quote, BigDecimal stop, BigDecimal oldLimit, Instant now) {
        var limit = freshBidLimit(quote, now);
        require(stop.signum() > 0 && limit.subtract(stop).compareTo(new BigDecimal("0.01")) >= 0
                && limit.compareTo(oldLimit) < 0, "No admissible lower limit above the existing stop");
        return limit;
    }

    private static BigDecimal freshBidLimit(JsonNode quote, Instant now) {
        var age = Duration.between(Instant.parse(quote.path("t").asText()), now);
        require(!age.isNegative() && age.compareTo(Duration.ofSeconds(2)) <= 0, "Stale exit quote");
        var bid = value(quote,"bp");
        require(bid.signum() > 0 && value(quote,"ap").compareTo(bid) >= 0
                && value(quote,"bs").signum() > 0 && value(quote,"as").signum() > 0, "Invalid exit quote");
        return bid.setScale(bid.compareTo(BigDecimal.ONE) < 0 ? 4 : 2, RoundingMode.DOWN);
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


