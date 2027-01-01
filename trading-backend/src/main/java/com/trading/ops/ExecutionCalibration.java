package com.trading.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.api.AlpacaClient;
import com.trading.persistence.TradeDatabase;
import com.trading.strategy.EtfEconomics;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** Read-only Alpaca sample. Never put account identifiers or fill prices on the health endpoint. */
public final class ExecutionCalibration {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final ObjectMapper JSON = new ObjectMapper();
    private volatile Result latest;
    private volatile String state = "PENDING";

    @FunctionalInterface
    interface Quotes { JsonNode before(String symbol, Instant submitted) throws Exception; }

    record Side(int candidates, int matched, int sessions, double weightedBps) {
        boolean usable() {
            return matched >= 5 && sessions >= 3 && matched*2 >= candidates
                    && Double.isFinite(weightedBps) && Math.abs(weightedBps) <= 100;
        }
    }
    private static final class Sample {
        int candidates, matched;
        double reference, adverse;
        final Set<LocalDate> dates = new HashSet<>();
        void add(LocalDate day, double notional, double difference) {
            dates.add(day);
            matched++;
            reference += notional;
            adverse += difference;
        }
        Side result() {
            return new Side(candidates,matched,dates.size(),matched==0 ? 0 : 10000*adverse/reference);
        }
    }

    record Result(Instant asOf, Side buys, Side sells, int rejected) {
        String status() {
            if (buys.usable() && sells.usable()) return "BOTH_SIDES";
            if (buys.usable()) return "BUY_ONLY";
            if (sells.usable()) return "SELL_ONLY";
            return buys.matched()+sells.matched()==0 ? "NO_REFERENCE" : "INSUFFICIENT";
        }
        double friction(double configured) {
            // The symmetric per-leg model stays conservative on each side. Never
            // use favorable price improvement to subsidize the other leg.
            double perLeg = configured/2;
            if (buys.usable()) perLeg = Math.max(perLeg,buys.weightedBps());
            if (sells.usable()) perLeg = Math.max(perLeg,sells.weightedBps());
            return 2*perLeg;
        }
    }

    public String status() {
        Result r=latest;
        return r!=null && expired(r) ? "STALE" : state;
    }
    private boolean expired(Result r) { return r.asOf().plus(Duration.ofDays(5)).isBefore(Instant.now()); }
    public double friction(double configured) {
        Result r=latest;
        return r==null || expired(r) ? configured : r.friction(configured);
    }

    // The persisted snapshot is private. Recompute usability and cost on every restore.
    void restore(String raw, Instant now) {
        if (raw==null) return;
        try {
            var row=JSON.readTree(raw);
            if (!"iex".equals(row.path("feed").asText())) return;
            var at=Instant.parse(required(row,"asOf"));
            if (at.isAfter(now) || at.isBefore(now.minus(Duration.ofDays(5)))) return;
            var buy=JSON.treeToValue(row.required("buy"),Side.class);
            var sell=JSON.treeToValue(row.required("sell"),Side.class);
            for (var side : List.of(buy,sell)) {
                if (side.candidates()<side.matched() || side.candidates()>100 || side.matched()<side.sessions()
                        || side.sessions()<0 || !Double.isFinite(side.weightedBps())) return;
            }
            var r=new Result(at,buy,sell,row.path("rejected").asInt());
            if (!buy.usable() && !sell.usable()) return;
            latest=r;
            state=r.status();
        } catch (Exception ignored) {
            // Invalid cache cannot disable the configured cost floor.
        }
    }

    private static String required(JsonNode row,String field) {
        String s=row.path(field).asText("");
        if (s.isBlank()) throw new IllegalArgumentException("Missing field");
        return s;
    }
    private static BigDecimal positive(JsonNode row,String field) {
        var v=new BigDecimal(required(row,field));
        if (v.signum()<=0 || v.scale() > 16 || v.scale() < -10 || v.doubleValue()>=1e10)
            throw new IllegalArgumentException("Invalid numeric evidence");
        return v;
    }
    static Result measure(JsonNode orders, JsonNode fills, Quotes quotes, Instant now) throws Exception {
        if (!orders.isArray() || !fills.isArray() || orders.size()>250 || fills.size()>100)
            throw new IllegalArgumentException("Unexpected broker response");
        var index=new HashMap<String,JsonNode>();
        for (var order:orders) if (index.put(required(order,"id"),order)!=null)
            throw new IllegalArgumentException("Duplicate broker order");
        var grouped=new LinkedHashMap<String,List<JsonNode>>();
        var seen=new HashSet<String>();
        for (var f:fills) {
            if (!"FILL".equals(required(f,"activity_type")) || !seen.add(required(f,"id")))
                throw new IllegalArgumentException("Ambiguous fill evidence");
            grouped.computeIfAbsent(required(f,"order_id"),k->new ArrayList<>()).add(f);
        }
        Sample buys=new Sample(), sells=new Sample();
        int rejected=0, requests=0;
        for (var entry:grouped.entrySet()) {
            var order=index.get(entry.getKey());
            if (order==null) { rejected++; continue; }
            try {
                String symbol=required(order,"symbol"), side=required(order,"side"), type=required(order,"type");
                if (!EtfEconomics.inUniverse(symbol)) continue;
                boolean buy=side.equals("buy");
                // Resting exits need a stop or limit benchmark, handled by the private observer.
                if (!(buy || side.equals("sell")) || !(type.equals("market") || buy && type.equals("limit"))) continue;
                Instant sent=Instant.parse(required(order,"submitted_at"));
                if (sent.isBefore(now.minus(Duration.ofDays(90))) || !sent.isBefore(now)) continue;
                Sample sample=buy ? buys : sells;
                sample.candidates++;
                BigDecimal qty=BigDecimal.ZERO, paid=BigDecimal.ZERO;
                for (var f:entry.getValue()) {
                    Instant time=Instant.parse(required(f,"transaction_time"));
                    if (!symbol.equals(required(f,"symbol")) || !side.equals(required(f,"side"))
                            || time.isBefore(sent) || time.isAfter(now)) throw new IllegalArgumentException();
                    var q=positive(f,"qty");
                    qty=qty.add(q);
                    paid=paid.add(q.multiply(positive(f,"price")));
                }
                // Truncated oldest order and quantity/VWAP disagreements never enter the model.
                if (qty.compareTo(positive(order,"filled_qty"))!=0
                        || paid.subtract(qty.multiply(positive(order,"filled_avg_price"))).abs()
                        .compareTo(qty.movePointLeft(4))>0) { rejected++; continue; }
                if (++requests>64) continue;
                var rows=quotes.before(symbol,sent).path("quotes").path(symbol);
                if (!rows.isArray() || rows.size()!=1) continue;
                var quote=rows.get(0);
                Instant at=Instant.parse(required(quote,"t"));
                if (!at.isBefore(sent) || at.isBefore(sent.minusSeconds(5))) continue;
                double bid=positive(quote,"bp").doubleValue(), ask=positive(quote,"ap").doubleValue();
                if (ask<bid) continue;
                double reference=(bid+ask)/2 * qty.doubleValue();
                sample.add(sent.atZone(ET).toLocalDate(),reference,(buy?1:-1)*(paid.doubleValue()-reference));
            } catch (InterruptedException stop) {
                throw stop;
            } catch (Exception missing) {
                rejected++;
            }
        }
        return new Result(now,buys.result(),sells.result(),rejected);
    }

    /** Independent client and thread. Rebuild from the latest window, never accumulate overlapping snapshots. */
    public void start(AlpacaClient client, TradeDatabase database, double configured) {
        Thread.ofVirtual().name("alpaca-etf-costs").start(()->{
            restore(database.loadBotState("engine24:calibration"),Instant.now());
            LocalDate done=null;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    var now=ZonedDateTime.now(ET);
                    if (!now.toLocalDate().equals(done) && ((now.getHour()<9 && (latest==null ||
                            latest.asOf().atZone(ET).toLocalDate().isBefore(now.toLocalDate()))) ||
                            !now.toLocalTime().isBefore(LocalTime.of(16,15)))) {
                        var orders=client.getOrderHistory(null,250);
                        var fills=client.getAccountActivities("FILL",100);
                        var result=measure(orders,fills,client::historicalEtfQuote,Instant.now());
                        database.saveBotState("engine24:calibration",JSON.writeValueAsString(Map.of(
                                "asOf",result.asOf().toString(),"feed","iex","buy",result.buys(),
                                "sell",result.sells(),"rejected",result.rejected(),
                                "baselineBps",configured,"effectiveBps",result.friction(configured))));
                        latest=result;
                        state=result.status();
                        if (now.getHour()>=16) done=now.toLocalDate();
                    }
                    Thread.sleep(Duration.ofMinutes(15));
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                } catch (Exception unavailable) {
                    state="UNAVAILABLE";
                    try { Thread.sleep(Duration.ofMinutes(30)); }
                    catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
                }
            }
        });
    }
}
