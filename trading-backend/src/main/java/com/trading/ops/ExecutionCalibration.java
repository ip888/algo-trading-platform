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
    private static final int ORDER_LIMIT = 250;
    private static final int FILL_LIMIT = 100;
    private static final int COVERAGE_VERSION = 2;
    private static final Duration LOOKBACK = Duration.ofDays(90);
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

    record Result(Instant asOf, Instant windowStartExclusive, Side buys, Side sells, int rejected) {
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
            // Legacy caches did not count missing order/fill evidence in coverage.
            if (!"iex".equals(row.path("feed").asText())
                    || !row.path("coverageVersion").isIntegralNumber()
                    || row.path("coverageVersion").asInt()!=COVERAGE_VERSION) return;
            var at=Instant.parse(required(row,"asOf"));
            if (at.isAfter(now) || at.isBefore(now.minus(Duration.ofDays(5)))) return;
            var start=Instant.parse(required(row,"windowStartExclusive"));
            if (!start.isBefore(at) || start.isBefore(at.minus(LOOKBACK))) return;
            var buy=JSON.treeToValue(row.required("buy"),Side.class);
            var sell=JSON.treeToValue(row.required("sell"),Side.class);
            for (var side : List.of(buy,sell)) {
                if (side.candidates()<side.matched() || side.candidates()>ORDER_LIMIT+FILL_LIMIT
                        || side.matched()>FILL_LIMIT || side.matched()<side.sessions()
                        || side.sessions()<0 || !Double.isFinite(side.weightedBps())) return;
            }
            if (buy.candidates()+sell.candidates()>ORDER_LIMIT+FILL_LIMIT
                    || buy.matched()+sell.matched()>FILL_LIMIT) return;
            int rejected=buy.candidates()+sell.candidates()-buy.matched()-sell.matched();
            if (!row.path("rejected").isIntegralNumber() || row.path("rejected").asInt()!=rejected) return;
            var r=new Result(at,start,buy,sell,rejected);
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
    private static BigDecimal nonnegative(JsonNode row,String field) {
        var v=new BigDecimal(required(row,field));
        if (v.signum()<0 || v.scale() > 16 || v.scale() < -10 || v.doubleValue()>=1e10)
            throw new IllegalArgumentException("Invalid numeric evidence");
        return v;
    }
    private static BigDecimal positive(JsonNode row,String field) {
        var v=nonnegative(row,field);
        if (v.signum()==0) throw new IllegalArgumentException("Invalid numeric evidence");
        return v;
    }

    // The API wrappers request one descending page each. A page at its limit may
    // be truncated, including rows tied at its last timestamp. Use only the
    // strict common interior of the two pages; never label the older tail as
    // complete. Non-ETF rows also count toward the page boundary.
    private static Instant pageLowerBound(JsonNode page, int limit, String timestamp, Instant lower) {
        if (page.size()!=limit) return lower;
        Instant previous=null;
        for (var row:page) {
            Instant time=Instant.parse(required(row,timestamp));
            if (previous!=null && time.isAfter(previous))
                throw new IllegalArgumentException("Cannot bound unordered broker page");
            previous=time;
        }
        return previous!=null && previous.isAfter(lower) ? previous : lower;
    }

    private static boolean inWindow(Instant time, Instant start, Instant end) {
        return time.isAfter(start) && time.isBefore(end);
    }

    private static Sample sideSample(String side, Sample buys, Sample sells) {
        return switch (side) {
            case "buy" -> buys;
            case "sell" -> sells;
            default -> throw new IllegalArgumentException("Unknown side of ETF evidence");
        };
    }

    // Unknown order type must not disappear from the denominator. An orphan
    // fill with an ETF symbol and a known side is counted conservatively even
    // though it could be a resting exit that would otherwise be excluded.
    private static Sample orphanCandidate(List<JsonNode> group, Instant start, Instant end,
                                          Sample buys, Sample sells) {
        String symbol=null, side=null;
        for (var f:group) {
            if (!inWindow(Instant.parse(required(f,"transaction_time")),start,end)) continue;
            String currentSymbol=required(f,"symbol"), currentSide=required(f,"side");
            if (symbol!=null && (!symbol.equals(currentSymbol) || !side.equals(currentSide)))
                throw new IllegalArgumentException("Conflicting orphan fill identity");
            symbol=currentSymbol;
            side=currentSide;
        }
        return symbol!=null && EtfEconomics.inUniverse(symbol) ? sideSample(side,buys,sells) : null;
    }

    static Result measure(JsonNode orders, JsonNode fills, Quotes quotes, Instant now) throws Exception {
        if (orders==null || fills==null || !orders.isArray() || !fills.isArray()
                || orders.size()>ORDER_LIMIT || fills.size()>FILL_LIMIT)
            throw new IllegalArgumentException("Unexpected broker response");
        Instant start=pageLowerBound(orders,ORDER_LIMIT,"submitted_at",now.minus(LOOKBACK));
        start=pageLowerBound(fills,FILL_LIMIT,"transaction_time",start);
        if (start.isAfter(now)) start=now; // there is no provable common interior

        var index=new LinkedHashMap<String,JsonNode>();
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
        int requests=0;

        // Iterate the order snapshot, not just the intersection. An eligible
        // order with positive filled_qty but no corresponding activity is
        // still a candidate. Unfilled orders without activities are not.
        for (var entry:index.entrySet()) {
            var order=entry.getValue();
            var group=grouped.getOrDefault(entry.getKey(),List.of());
            String symbol=required(order,"symbol"), side=required(order,"side");
            // An inconsistent fill must not silently disappear because its
            // supposed order is outside the universe or on an excluded side.
            if (!group.isEmpty()) {
                for (var f:group) {
                    if (inWindow(Instant.parse(required(f,"transaction_time")),start,now)
                            && (!symbol.equals(required(f,"symbol")) || !side.equals(required(f,"side")))
                            && EtfEconomics.inUniverse(required(f,"symbol")))
                        throw new IllegalArgumentException("Conflicting order/fill identity");
                }
            }
            if (!EtfEconomics.inUniverse(symbol)) continue;
            Instant sent=Instant.parse(required(order,"submitted_at"));
            if (!inWindow(sent,start,now)) continue;
            Sample sample=sideSample(side,buys,sells);
            boolean buy=side.equals("buy");
            String type=required(order,"type");
            if (!Set.of("market","limit","stop","stop_limit","trailing_stop").contains(type))
                throw new IllegalArgumentException("Unknown ETF order type");
            // Resting exits need a stop or limit benchmark, handled by the private observer.
            if (!(type.equals("market") || buy && type.equals("limit"))) continue;

            BigDecimal reportedQty=null;
            try { reportedQty=nonnegative(order,"filled_qty"); }
            catch (RuntimeException invalid) { /* cannot prove the absence of fills */ }
            if (reportedQty!=null && reportedQty.signum()==0 && group.isEmpty()) continue;
            sample.candidates++;
            if (reportedQty==null || reportedQty.signum()==0 || group.isEmpty()) continue;

            try {
                BigDecimal qty=BigDecimal.ZERO, paid=BigDecimal.ZERO;
                for (var f:group) {
                    Instant time=Instant.parse(required(f,"transaction_time"));
                    if (!symbol.equals(required(f,"symbol")) || !side.equals(required(f,"side"))
                            || time.isBefore(sent) || !time.isBefore(now)) throw new IllegalArgumentException();
                    var q=positive(f,"qty");
                    qty=qty.add(q);
                    paid=paid.add(q.multiply(positive(f,"price")));
                }
                // Quantity/VWAP disagreements and partial page tails never enter the model.
                if (qty.compareTo(reportedQty)!=0
                        || paid.subtract(qty.multiply(positive(order,"filled_avg_price"))).abs()
                        .compareTo(qty.movePointLeft(4))>0) continue;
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
                // Already in the denominator; never convert absent evidence to a success.
            }
        }
        // The opposite anti-join: one candidate per unmatched ETF fill group,
        // not per activity row. Its price/type cannot be validated without the order.
        for (var entry:grouped.entrySet()) {
            if (index.containsKey(entry.getKey())) continue;
            Sample sample=orphanCandidate(entry.getValue(),start,now,buys,sells);
            if (sample!=null) sample.candidates++;
        }
        int rejected=buys.candidates+sells.candidates-buys.matched-sells.matched;
        return new Result(now,start,buys.result(),sells.result(),rejected);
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
                        // Freeze the upper bound before either read. Concurrent fills
                        // beyond that time cannot be used to support the earlier sample.
                        var asOf=now.toInstant();
                        var orders=client.getOrderHistory(null,ORDER_LIMIT);
                        var fills=client.getAccountActivities("FILL",FILL_LIMIT);
                        var result=measure(orders,fills,client::historicalEtfQuote,asOf);
                        database.saveBotState("engine24:calibration",JSON.writeValueAsString(Map.of(
                                "asOf",result.asOf().toString(),"feed","iex","buy",result.buys(),
                                "sell",result.sells(),"rejected",result.rejected(),
                                "coverageVersion",COVERAGE_VERSION,
                                "windowStartExclusive",result.windowStartExclusive().toString(),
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
