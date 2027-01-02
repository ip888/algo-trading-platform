package com.trading.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.trading.api.ResilientBrokerClient;
import com.trading.persistence.TradeDatabase;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/** Narrow read-only broker proof for a recovered terminal partial already closed locally. */
final class TerminalPartialSettlement {
    private TerminalPartialSettlement() {}

    static boolean requiresExactPartialProof(JsonNode order) {
        if (order == null || !order.isObject()) return false;
        String state = order.path("status").textValue();
        if ("partially_filled".equals(state)) return true;
        if (!"canceled".equals(state) && !"expired".equals(state) && !"rejected".equals(state)) return false;
        try {
            return decimal(order, "filled_qty").signum() != 0;
        } catch (RuntimeException invalid) { return true; }
    }

    static boolean matchesFullQuantity(JsonNode order, double intended) {
        return order != null && exact(order,"filled_qty",intended);
    }

    /** Do not fall back to aggregate SELL history after a terminal partial fails exact proof. */
    static boolean resolve(TradeDatabase db, ResilientBrokerClient client,
                           TradeDatabase.BrokerEntryIntent entry, TradeDatabase.UrgentExitIncident incident) {
        if (entry == null || !"alpaca".equals(entry.broker()) || !"ACKNOWLEDGED".equals(entry.state())
                || !canonical(entry.clientOrderId()) || !canonical(entry.symbol())
                || !Double.isFinite(entry.intendedQty()) || entry.intendedQty() <= 0) return false;
        long started = System.nanoTime();
        var sell = db.getBrokerExitIntent(entry.broker(), entry.symbol());
        if (sell == null || !"CONSUMED".equals(sell.state()) || !canonical(sell.clientOrderId())
                || sell.clientOrderId().equals(entry.clientOrderId()) || !Double.isFinite(sell.quantity())
                || sell.quantity() <= 0 || sell.quantity() >= entry.intendedQty()) return false;
        // Read both identifiers directly; the terminal state must agree on each lookup.
        var buy = client.getOrderByClientOrderId(entry.clientOrderId());
        if (buy == null || !("canceled".equals(buy.path("status").textValue())
                || "expired".equals(buy.path("status").textValue()))
                || !identity(buy, entry.clientOrderId(), entry.symbol(), "buy")
                || !exact(buy, "qty", entry.intendedQty()) || !exact(buy, "filled_qty", sell.quantity())) return false;
        var buyAgain = client.getOrderById(buy.path("id").textValue());
        if (!same(buy, buyAgain)) return false;
        var sale = client.getOrderByClientOrderId(sell.clientOrderId());
        if (!identity(sale, sell.clientOrderId(), entry.symbol(), "sell")
                || !"filled".equals(sale.path("status").textValue())
                || buy.path("id").equals(sale.path("id"))
                || !exact(sale, "qty", sell.quantity()) || !exact(sale, "filled_qty", sell.quantity())) return false;
        if (!same(sale, client.getOrderById(sale.path("id").textValue()))) return false;
        final double buyPrice, sellPrice;
        final Instant terminal, soldAt;
        try {
            buyPrice = positiveExactDouble(buy, "filled_avg_price");
            sellPrice = positiveExactDouble(sale, "filled_avg_price");
            terminal = Instant.parse(buy.path("canceled".equals(buy.path("status").textValue())
                    ? "canceled_at" : "expired_at").textValue());
            soldAt = Instant.parse(sale.path("filled_at").textValue());
            Instant now = Instant.now();
            if (terminal.isAfter(soldAt) || soldAt.isAfter(now)
                    || terminal.isBefore(Instant.parse(buy.path("submitted_at").textValue()))) return false;
        } catch (RuntimeException invalid) { return false; }
        // Take fresh complete observations AFTER validating the linked orders.
        var positions = client.getPositions();
        if (positions == null || positions.stream().anyMatch(p -> p == null || !canonical(p.symbol())
                || entry.symbol().equalsIgnoreCase(p.symbol()))) return false;
        var orders = client.getOpenOrders(entry.symbol());
        if (orders == null || !orders.isArray() || !orders.isEmpty()) return false;
        // A slow/blocked broker/DB read is not a fresh observation. This is bounded
        // local sampling, not an atomic cross-system inventory snapshot.
        long deadline = started + TimeUnit.SECONDS.toNanos(30);
        if (System.nanoTime() - deadline >= 0) return false;
        return db.resolveTerminalPartialSettlement(entry, incident, buy.path("id").textValue(),
                sell, buyPrice, sellPrice, soldAt, deadline);
    }

    private static boolean identity(JsonNode n, String client, String symbol, String side) {
        return n != null && n.isObject() && canonical(n.path("id").textValue())
                && client.equals(n.path("client_order_id").textValue())
                && symbol.equals(n.path("symbol").textValue()) && side.equals(n.path("side").textValue())
                && noLink(n, "replaces") && noLink(n, "replaced_by");
    }

    private static boolean same(JsonNode a, JsonNode b) {
        if (!identity(b,a.path("client_order_id").textValue(),a.path("symbol").textValue(),a.path("side").textValue()))
            return false;
        for (String field : new String[]{"id","status","filled_at","canceled_at","expired_at","submitted_at"}) {
            if (!a.path(field).equals(b.path(field))) return false;
        }
        try {
            for (String field : new String[]{"qty","filled_qty","filled_avg_price"})
                if (decimal(a,field).compareTo(decimal(b,field)) != 0) return false;
            return true;
        } catch (RuntimeException invalid) { return false; }
    }

    private static boolean canonical(String s) { return s != null && !s.isBlank() && s.equals(s.strip()); }
    private static boolean noLink(JsonNode n,String field) {
        var v=n.path(field);
        return v.isMissingNode() || v.isNull() || (v.isTextual() && v.textValue().isBlank());
    }
    private static BigDecimal decimal(JsonNode n,String field) {
        var v=n.path(field);
        if (!v.isNumber() && !v.isTextual()) throw new NumberFormatException(field);
        return new BigDecimal(v.asText());
    }
    private static boolean exact(JsonNode n,String field,double value) {
        try { return Double.isFinite(value) && decimal(n,field).compareTo(BigDecimal.valueOf(value))==0; }
        catch (RuntimeException invalid) { return false; }
    }
    private static double positiveExactDouble(JsonNode n,String field) {
        double v=decimal(n,field).doubleValue();
        if (v <= 0 || !exact(n,field,v)) throw new NumberFormatException(field);
        return v;
    }
}
