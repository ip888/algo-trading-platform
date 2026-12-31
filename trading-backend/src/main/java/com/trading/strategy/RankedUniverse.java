package com.trading.strategy;

import com.trading.analysis.DecisionCycle;
import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import java.time.*;
import java.util.*;
import java.util.function.Function;

/** Per-profile, single-threaded read model. Never caches an order, funds or execution price. */
public final class RankedUniverse {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final Set<String> SOURCES = Set.of("ORB","TREND","MOMENTUM","MEAN_REVERSION");

    public record Pick(String symbol, MarketRegime regime, Instant end, double reference,
                       String market, List<IntradayEngine.Proposal> proposals,
                       double dollarVolume, double rangeFraction) {
        public Pick { proposals = List.copyOf(proposals); }
        public Optional<IntradayEngine.Proposal> best() {
            return proposals.stream().filter(p -> p.eligible() && SOURCES.contains(p.source())
                    && Double.isFinite(p.score()) && p.score() > 0 && p.score() <= 1)
                    .sorted(Comparator.comparingDouble(IntradayEngine.Proposal::score).reversed()
                            .thenComparing(IntradayEngine.Proposal::source)).findFirst();
        }
        private boolean eligible(String source) {
            return proposals.stream().anyMatch(p -> source.equals(p.source()) && p.eligible()
                    && Double.isFinite(p.score()) && p.score()>0 && p.score()<=1);
        }

        /** For ordinary longs require this evidence in WEAK_BEAR and prefer
         * it when allocating a scarce slot in RANGE_BOUND. */
        public boolean qualityConfirmed() {
            if (regime != MarketRegime.WEAK_BEAR && regime != MarketRegime.RANGE_BOUND)
                return true;
            if (eligible("MEAN_REVERSION")) return true;
            if (eligible("ORB") && eligible("MOMENTUM")) return true;
            return "UP".equals(market) && eligible("TREND") && eligible("MOMENTUM");
        }
        double priority(double raw) {
            if (qualityConfirmed() || "DOWN".equals(market)) return raw;
            // Qualified scores lie in [0.60,1]. Keep a strictly lower tier
            // for sideways continuations. This score never controls sizing.
            return regime == MarketRegime.RANGE_BOUND ? raw/2 : 0.0;
        }
        public double score() { return priority(best().map(IntradayEngine.Proposal::score).orElse(0.0)); }
        /** Re-rank only candidates with confirmed supply and a fresh whole-share quote.
         * Discount orders above 0.1% of recent five-minute turnover and moves
         * smaller than assumed friction. Keep the two quality bands disjoint.
         * This is scan order only. Actual sizing always uses refreshed funds. */
        public double capitalPriority(double price, double ceiling, double frictionBps) {
            double raw = score();
            if (!(raw>0 && price>0 && price<=ceiling && Double.isFinite(ceiling)
                    && dollarVolume>0 && Double.isFinite(dollarVolume) && rangeFraction>=0
                    && Double.isFinite(rangeFraction) && frictionBps>=0 && frictionBps<10000)) return 0;
            double shares = Math.floor(ceiling/price);
            double planned = shares*price;
            if (!(planned>0 && Double.isFinite(planned))) return 0;
            double depth = Math.min(1,.001*dollarVolume/planned);
            double movement = frictionBps==0 ? 1 : Math.min(1,rangeFraction*10000/frictionBps);
            double fit = planned/ceiling;
            return raw*(.86 + .08*depth + .04*movement + .02*fit);
        }

        public boolean current(String name, MarketRegime mode, Instant cut) {
            return cut != null && symbol.equals(name) && regime == mode && end.equals(boundary(cut))
                    && !cut.isBefore(end) && cut.isBefore(end.plusSeconds(120));
        }
    }

    public record Snapshot(Map<String,Pick> picks, String market, int missing, Instant end) {
        public Snapshot { picks = Map.copyOf(picks); }
        /** Stable for unscored candidates. Caller supplies only affordable, fresh,
         * unheld names after honoring existing fractional rejections. */
        public void prioritize(List<String> possible, Map<String,Bar> prices, double ceiling,
                               double frictionBps, MarketRegime mode, Instant now) {
            if (!(ceiling>0 && Double.isFinite(ceiling))) return;
            var scores = new HashMap<String,Double>();
            for (String s: possible) {
                var p = picks.get(s);
                var b = prices.get(s);
                if (p!=null && b!=null && p.current(s,mode,now))
                    scores.put(s,p.capitalPriority(b.close(),ceiling,frictionBps));
            }
            possible.sort(Comparator.comparingDouble(s -> -scores.getOrDefault(s,0.0)));
        }
        public Set<String> order(Collection<String> input, Collection<String> held) {
            var sorted = new ArrayList<>(input);
            // Stable sort. Existing position checks always precede new candidates.
            sorted.sort(Comparator.comparingInt((String s) -> held.contains(s) ? 0 : 1)
                    .thenComparingDouble(s -> picks.containsKey(s) ? -picks.get(s).score() : 0)
                    .thenComparingDouble(s -> picks.containsKey(s) && picks.get(s).score()>0
                            ? -picks.get(s).dollarVolume() : 0)
                    .thenComparingDouble(s -> picks.containsKey(s) && picks.get(s).score()>0
                            ? picks.get(s).rangeFraction() : 0));
            return new LinkedHashSet<>(sorted);
        }
    }

    static Instant boundary(Instant cut) {
        return Instant.ofEpochSecond(Math.floorDiv(cut.getEpochSecond(),300)*300);
    }

    private static List<Bar> closed(List<Bar> input, Instant edge) {
        var open = edge.atZone(ET).toLocalDate().atTime(9,30).atZone(ET).toInstant();
        if (edge.isBefore(open.plusSeconds(300)) || edge.isAfter(open.plusSeconds(390*60))) return List.of();
        var rows = DecisionCycle.completed(input,"5Min",edge).stream()
                .filter(b -> !b.timestamp().isBefore(open)).toList();
        if (rows.size() != Duration.between(open,edge).toSeconds()/300) return List.of();
        for (int i=0;i<rows.size();i++) {
            var b = rows.get(i);
            if (!b.timestamp().equals(open.plusSeconds(300L*i)) || !(b.low()>0)
                    || !(b.low()<=Math.min(b.open(),b.close()) && Math.max(b.open(),b.close())<=b.high())
                    || !Double.isFinite(b.high()) || b.volume()<=0) return List.of();
        }
        return rows;
    }

    public static Pick pick(String symbol, List<Bar> bars, List<Bar> spy, MarketRegime regime,
                            boolean inverse, Instant now) {
        Instant end = boundary(now);
        return compute(symbol,closed(bars,end),closed(spy,end),regime,inverse,end);
    }

    private static Pick compute(String symbol, List<Bar> bars, List<Bar> spy, MarketRegime regime,
                                boolean inverse, Instant end) {
        if (bars.isEmpty() || spy.isEmpty() || regime == null) return null;
        String market = IntradayEngine.market(spy);
        var tail = bars.subList(Math.max(0,bars.size()-6),bars.size());
        double liquidity = tail.stream().mapToDouble(b -> b.volume()*b.close()).average().orElse(0);
        double range = tail.stream().mapToDouble(b -> (b.high()-b.low())/b.close()).average().orElse(0);
        if (!Double.isFinite(liquidity) || !Double.isFinite(range)) return null;
        return new Pick(symbol,regime,end,bars.getLast().close(),market,
                IntradayEngine.evaluate(bars,spy,regime,inverse),liquidity,range);
    }

    private Instant cachedEnd;
    private final Map<String,List<Bar>> cache = new HashMap<>();
    private final Map<String,Instant> consumed = new HashMap<>();
    private List<Bar> load(String symbol, Instant end, Function<String,List<Bar>> fetch) {
        try {
            return cache.computeIfAbsent(symbol,s -> {
                var rows = closed(fetch.apply(s),end);
                return rows.isEmpty() ? null : rows;
            });
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Fetch the benchmark once. Only successful completed series survive a repeat scan. */
    public Snapshot scan(DecisionCycle cycle, Collection<String> targets, Collection<String> held,
                         Set<String> inverse, MarketRegime mode, Function<String,List<Bar>> fetch) {
        Instant end = boundary(cycle.through());
        if (!end.equals(cachedEnd)) {
            cache.clear();
            cachedEnd = end;
        }
        if (!cycle.ready() || mode == null || mode == MarketRegime.HIGH_VOLATILITY
                || targets.isEmpty()) return new Snapshot(Map.of(),"UNKNOWN",0,end);
        var spy = load("SPY",end,fetch);
        if (spy == null) return new Snapshot(Map.of(),"UNKNOWN",1,end);
        Map<String,Pick> picks = new HashMap<>();
        int missing = 0;
        for (String symbol : targets) {
            if (held.contains(symbol)) continue;
            var bars = load(symbol,end,fetch);
            if (bars == null) { missing++; continue; }
            var p = compute(symbol,bars,spy,mode,inverse.contains(symbol),end);
            if (p!=null) picks.put(symbol,p);
            else missing++;
        }
        return new Snapshot(picks,IntradayEngine.market(spy),missing,end);
    }

    /** Consume once per closed slot. Existing durable order intents still govern restarts. */
    public Pick take(Snapshot snapshot, String symbol, MarketRegime mode, Instant through) {
        if (snapshot == null) return null;
        var pick = snapshot.picks().get(symbol);
        if (pick==null || !pick.current(symbol,mode,through)
                || !pick.end().isAfter(consumed.getOrDefault(symbol,Instant.MIN))) return null;
        consumed.put(symbol,pick.end());
        return pick;
    }
}
