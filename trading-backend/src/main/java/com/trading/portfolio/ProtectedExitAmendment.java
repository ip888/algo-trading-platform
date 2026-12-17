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
    private static final int MAX_REPLACEMENTS = 16;
    private static final Object[] mutationLocks = new Object[64];
    static {
        java.util.Arrays.setAll(mutationLocks, ignored -> new Object());
    }

    /** Serialize local symbol mutations with stop updates and urgent exits. */
    static Object mutationLock(String broker, String symbol) {
        return mutationLocks[Math.floorMod(java.util.Objects.hash(
                broker.toLowerCase(java.util.Locale.ROOT), symbol.toUpperCase(java.util.Locale.ROOT)), mutationLocks.length)];
    }

    static ProfitTargetOutcome request(ResilientBrokerClient client, TradeDatabase database, String broker,
                        String symbol, double qty, JsonNode orders) {
        return request(client, database, broker, symbol, qty, orders, null);
    }

    enum ProfitTargetOutcome { NATIVE_TARGET_WORKING, WAITING_FOR_EXECUTABLE_PRICE, AMENDMENT_PENDING, AMENDMENT_ACKNOWLEDGED }

    /** Optional exchange close deadline, rechecked after reads and durable claim. */
    static ProfitTargetOutcome request(ResilientBrokerClient client, TradeDatabase database, String broker,
                                        String symbol, double qty, JsonNode orders, Instant notAfter) {
        synchronized (mutationLock(broker, symbol)) {
            return requestInternal(client, database, broker, symbol, qty, orders, notAfter, null);
        }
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
        synchronized (mutationLock(broker, symbol)) {
            return requestInternal(client, database, broker, symbol, qty, orders, notAfter, minimumPrice);
        }
    }

    private static ProfitTargetOutcome requestInternal(ResilientBrokerClient client, TradeDatabase database,
                                                        String broker, String symbol, double qty, JsonNode orders,
                                                        Instant notAfter, BigDecimal minimumPrice) {
        require(notAfter == null || Instant.now().isBefore(notAfter), "Exit deadline elapsed");
        try (var scope = client.beginMutationScope()) {
            return requestAdmitted(client, database, broker, symbol, qty, orders, notAfter, minimumPrice);
        }
    }

    private static ProfitTargetOutcome requestAdmitted(ResilientBrokerClient client, TradeDatabase database,
            String broker, String symbol, double qty, JsonNode orders, Instant notAfter, BigDecimal minimumPrice) {
        require(notAfter == null || Instant.now().isBefore(notAfter), "Exit deadline elapsed");
        var lots = database.openReconciliationLots(broker).stream().filter(l -> symbol.equals(l.symbol())).toList();
        require(lots.size() == 1, "No unique open lot");
        var lot = lots.getFirst();
        require(lot.entryClientId() != null && !lot.entryClientId().isBlank() && lot.alreadySold() == 0
                && lot.exitClientId() == null && qty > 0 && Double.isFinite(qty)
                && qty == lot.quantity(), "Position or lot identity changed");
        require(lot.observedTargetId() == null && lot.observedTargetQty() == 0,
                "Observed partial target requires fill reconciliation");
        var previous = database.getExitAmendment(lot.id());
        JsonNode target = null, stop = null;
        String parentId;
        String rootId;
        if (previous == null) {
            var parent = FlatExitReconciliation.filledBracketParent(client, lot, lot.entryClientId());
            require(parent != null, "Unknown parent bracket");
            parentId = id(parent);
            var legs = parent.path("legs");
            require(legs.isArray() && legs.size() == 2, "Expected exactly two original bracket legs");
            for (var leg : legs) {
                require(working(leg, symbol, qty) && original(leg), "Expected an immutable zero-fill bracket leg");
                if ("limit".equals(leg.path("type").textValue())) target = leg;
                if ("stop".equals(leg.path("type").textValue())) stop = leg;
            }
            require(target != null && stop != null, "Expected a limit and stop-market leg");
            rootId = id(target);
        } else {
            // Ordinary profit targets are one-shot. Only an urgent exit may
            // supersede a proven acknowledged, zero-fill, linked working limit.
            if (minimumPrice != null) return ProfitTargetOutcome.AMENDMENT_PENDING;
            var verified = verifyAmendment(client, lot, previous);
            require(verified.accepted() && verified.lineageSize() < MAX_REPLACEMENTS,
                    "Prior exit amendment not proven or chain bound reached");
            target = verified.target();
            stop = verified.stop();
            parentId = previous.parentId();
            rootId = previous.rootTakeProfitId();
            if (previous.replacementId() == null) {
                // Recover lost acknowledgement only from the exact linked successor.
                database.acknowledgeExitAmendment(lot.id(), previous.clientId(), id(target));
                previous = database.getExitAmendment(lot.id());
                require(previous != null && id(target).equals(previous.replacementId()),
                        "Amendment ownership changed");
            }
        }
        require(working(target, symbol, qty) && working(stop, symbol, qty)
                && !id(target).equals(id(stop)) && !parentId.equals(id(target)) && !parentId.equals(id(stop)),
                "Active bracket or zero-fill identity changed");
        require(exactOpenPair(orders, target, stop, symbol, qty),
                "Open-order book no longer matches the linked bracket");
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
            var executable = freshBidLimit(quote.path("quote"), Instant.now());
            if (executable.compareTo(oldLimit) >= 0) return ProfitTargetOutcome.NATIVE_TARGET_WORKING;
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
                limit.toPlainString(), rootId);
        require(notAfter == null || Instant.now().isBefore(notAfter), "Exit deadline elapsed before claim");
        require(freshBidLimit(quote.path("quote"), Instant.now()).compareTo(limit) == 0, "Exit quote expired");
        var quoteDeadline = Instant.parse(quote.path("quote").path("t").asText()).plusSeconds(2);
        Instant dispatchDeadline = notAfter == null || quoteDeadline.isBefore(notAfter) ? quoteDeadline : notAfter;
        require(Instant.now().isBefore(dispatchDeadline), "Exit quote expired before claim");
        require(previous == null
                ? database.claimProtectedExitForLot(intent, lot, broker, minimumPrice != null)
                : database.advanceExitAmendment(previous, intent, lot, broker, symbol),
                "Another exit owns the lot or urgent exit has precedence");
        JsonNode replacement;
        try {
            replacement = client.amendExitLimitBefore(tpId, clientId, limit, dispatchDeadline);
        } catch (ResilientBrokerClient.MutationDeadlineElapsed notSubmitted) {
            // Only the adapter's typed pre-delegate deadline exception proves no
            // PATCH left this process. A timeout or any other error is ambiguous.
            // Do not delete any changed row or remove the urgent-exit incident.
            try {
                boolean restored = previous == null
                        ? database.releaseKnownUnsubmittedAmendment(intent, lot, broker, symbol)
                        : database.restoreKnownUnsubmittedAmendment(intent, previous, lot, broker, symbol);
                if (!restored) {
                    notSubmitted.addSuppressed(new IllegalStateException("Unsubmitted amendment ownership changed"));
                }
            } catch (RuntimeException cleanupFailure) {
                notSubmitted.addSuppressed(cleanupFailure);
            }
            throw notSubmitted;
        }
        String replacementId = id(replacement);
        require(!replacementId.equals(tpId) && !replacementId.equals(parentId) && !replacementId.equals(id(stop))
                && tpId.equals(replacement.path("replaces").textValue())
                && clientId.equals(replacement.path("client_order_id").textValue())
                && symbol.equals(replacement.path("symbol").textValue())
                && "sell".equals(replacement.path("side").textValue())
                && "limit".equals(replacement.path("type").textValue())
                && !"rejected".equals(replacement.path("status").textValue())
                && replacement.path("replaced_by").asText("").isBlank()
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
        synchronized (mutationLock(broker, symbol)) {
            if (!Double.isFinite(qty) || qty <= 0) return false;
            try (var scope = client.beginMutationScope()) {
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
                require(sameLong(client, symbol, qty) && noOpenOrders(client, symbol),
                        "Position or working-order inventory changed");
                var verified = verifyAmendment(client, lot, amendment);
                require(terminalZero(verified.target()) && terminalZero(verified.stop())
                        && value(verified.stop(), "qty").compareTo(BigDecimal.valueOf(qty)) == 0,
                        "Terminal zero-fill proof unavailable");
                require(noOpenOrders(client, symbol) && sameLong(client, symbol, qty)
                        && noOpenOrders(client, symbol), "Position or working-order inventory changed during reconciliation");
                // The urgent incident stays in place.
                return database.releaseTerminalNoFillAmendment(amendment, lot, broker, symbol);
            } catch (RuntimeException unavailable) {
                return false;
            }
        }
    }

    record VerifiedAmendment(JsonNode target, JsonNode stop, boolean accepted, int lineageSize) {}

    /**
     * Fetch and validate the durable root -> predecessor -> exact current attempt.
     * Every superseded limit must have zero fills; partial quantities are never
     * added across replaced orders. One active child is allowed, and the original
     * stop must still belong to the original parent bracket.
     */
    static VerifiedAmendment verifyAmendment(ResilientBrokerClient client,
                                             TradeDatabase.ReconciliationLot lot,
                                             TradeDatabase.ExitAmendment amendment) {
        require(amendment != null && amendment.lotId() == lot.id() && lot.entryClientId() != null
                && lot.exitClientId() == null && lot.alreadySold() == 0
                && Double.isFinite(lot.quantity()) && lot.quantity() > 0,
                "Amendment lot identity changed");
        String symbol = lot.symbol();
        double qty = lot.quantity();
        var price = new BigDecimal(amendment.targetPrice());
        require(price.signum() > 0, "Invalid persisted amendment price");
        var parent = FlatExitReconciliation.filledBracketParent(client, lot, lot.entryClientId());
        require(parent != null && amendment.parentId().equals(id(parent)), "Unknown parent bracket");
        var stop = client.getOrderById(amendment.stopId());
        require(exactLegIdentity(stop, amendment.stopId(), symbol, "stop") && original(stop)
                && !id(parent).equals(id(stop)), "Original protective stop not reconciled");

        var lineage = new HashSet<String>();
        String nodeId = amendment.rootTakeProfitId();
        String predecessor = null;
        JsonNode node;
        while (true) {
            require(lineage.size() < MAX_REPLACEMENTS && !nodeId.equals(amendment.stopId())
                    && !nodeId.equals(amendment.parentId()) && lineage.add(nodeId), "Invalid or cyclic replacement chain");
            node = client.getOrderById(nodeId);
            require(exactLeg(node, nodeId, symbol, "limit", qty)
                    && (predecessor == null ? node.path("replaces").asText("").isBlank()
                        : predecessor.equals(node.path("replaces").textValue())),
                    "Invalid replacement backlink");
            if (nodeId.equals(amendment.takeProfitId())) break;
            require("replaced".equals(node.path("status").textValue()) && value(node, "filled_qty").signum() == 0,
                    "Prior replacement not proven zero-fill");
            predecessor = nodeId;
            nodeId = node.path("replaced_by").textValue();
            require(nodeId != null && !nodeId.isBlank(), "Missing replacement successor");
        }
        String oldId = id(node);
        boolean accepted = "replaced".equals(node.path("status").textValue());
        JsonNode current;
        if (accepted) {
            String successor = node.path("replaced_by").textValue();
            require(successor != null && !successor.equals(amendment.parentId()) && !successor.equals(amendment.stopId())
                    && lineage.add(successor) && value(node, "filled_qty").signum() == 0
                    && (amendment.replacementId() == null || amendment.replacementId().equals(successor)),
                    "Current amendment predecessor is not zero-fill");
            var lookup = client.getOrderByClientOrderId(amendment.clientId());
            require(successor.equals(id(lookup))
                    && amendment.clientId().equals(lookup.path("client_order_id").textValue()),
                    "Current successor lookup unavailable");
            current = client.getOrderById(successor);
            require(exactLeg(current, successor, symbol, "limit", qty)
                    && amendment.clientId().equals(current.path("client_order_id").textValue())
                    && oldId.equals(current.path("replaces").textValue())
                    && current.path("replaced_by").asText("").isBlank()
                    && value(current, "limit_price").compareTo(price) == 0,
                    "Exact current successor unavailable");
        } else {
            // Prove the attempt was rejected, not simply missing; the original
            // predecessor is then the effective limit. A missing lookup is unknown.
            require(amendment.replacementId() == null && node.path("replaced_by").asText("").isBlank(),
                    "Current amendment pending");
            var rejection = client.getOrderByClientOrderId(amendment.clientId());
            String rejectionId = id(rejection);
            require(!lineage.contains(rejectionId) && !rejectionId.equals(amendment.parentId())
                    && !rejectionId.equals(amendment.stopId())
                    && amendment.clientId().equals(rejection.path("client_order_id").textValue()),
                    "Unknown rejected amendment");
            rejection = client.getOrderById(rejectionId);
            require(exactLeg(rejection, rejectionId, symbol, "limit", qty)
                    && amendment.clientId().equals(rejection.path("client_order_id").textValue())
                    && oldId.equals(rejection.path("replaces").textValue())
                    && "rejected".equals(rejection.path("status").textValue()) && terminalZero(rejection)
                    && value(rejection, "limit_price").compareTo(price) == 0, "Rejected amendment not proven");
            current = node;
        }
        var legs = parent.path("legs");
        require(legs.isArray() && legs.size() == 2, "Parent bracket legs unavailable");
        boolean linkedLimit = false, linkedStop = false;
        for (var leg : legs) {
            if ("limit".equals(leg.path("type").textValue()) && symbol.equals(leg.path("symbol").textValue())
                    && "sell".equals(leg.path("side").textValue()) && lineage.contains(id(leg))) linkedLimit = true;
            if ("stop".equals(leg.path("type").textValue()) && symbol.equals(leg.path("symbol").textValue())
                    && "sell".equals(leg.path("side").textValue()) && amendment.stopId().equals(id(leg))) linkedStop = true;
        }
        require(linkedLimit && linkedStop, "Parent bracket linkage changed");
        return new VerifiedAmendment(current, stop, accepted, lineage.size());
    }

    private static boolean exactOpenPair(JsonNode orders, JsonNode target, JsonNode stop, String symbol, double qty) {
        if (orders == null || !orders.isArray() || orders.size() != 2) return false;
        boolean foundTarget = false, foundStop = false;
        for (var order : orders) {
            if (!working(order, symbol, qty)) return false;
            if (id(target).equals(id(order)) && "limit".equals(order.path("type").textValue())
                    && value(order, "limit_price").compareTo(value(target, "limit_price")) == 0
                    && order.path("replaces").asText("").equals(target.path("replaces").asText(""))
                    && order.path("replaced_by").asText("").isBlank()) foundTarget = true;
            if (id(stop).equals(id(order)) && "stop".equals(order.path("type").textValue())
                    && value(order, "stop_price").compareTo(value(stop, "stop_price")) == 0 && original(order)) foundStop = true;
        }
        return foundTarget && foundStop;
    }

    private static boolean original(JsonNode order) {
        return order.path("replaces").asText("").isBlank() && order.path("replaced_by").asText("").isBlank();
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
        return exactLegIdentity(leg, expectedId, symbol, type)
                && value(leg, "qty").compareTo(BigDecimal.valueOf(qty)) == 0;
    }

    private static boolean exactLegIdentity(JsonNode leg, String expectedId, String symbol, String type) {
        return expectedId.equals(id(leg)) && symbol.equals(leg.path("symbol").textValue())
                && "sell".equals(leg.path("side").textValue()) && type.equals(leg.path("type").textValue());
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


