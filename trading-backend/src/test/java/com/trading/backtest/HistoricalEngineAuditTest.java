package com.trading.backtest;

import com.trading.analysis.*;
import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import com.trading.config.Config;
import com.trading.strategy.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static com.trading.backtest.SessionSimulator.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Historical entry comparison, not live P&L. Incumbent and combined use the
 * same flat-position StrategyManager scan. No broker side effects or fill-based
 * strategy cooldowns. All arms use identical portfolio rules and bracket exits.
 * Equal-weight basket scenarios only, no historical SPY, VIX, inverse ETFs or news.
 */
@EnabledIfSystemProperty(named="engine.audit", matches="true")
class HistoricalEngineAuditTest {
    private static final Map<String,String> PINS = Map.of(
        "AAPL", "73b45457ea28a5cf8795e3252a7a82724aae6bfb",
        "NVDA", "6e7a209ab703f424a1f445f02bd7d217159dc5d9",
        "META", "59af2935cdb80daf15ced94cfd5bf457d9d999e1",
        "MSFT", "44fd54ed2e95a257a251337fe711f0940202223b",
        "AMD", "ba5c3595fd8f4e5aa482599b783b96d68c84a200");

    // AMZN and GOOG were excluded before the second run because the vendor files
    // contain negative lows and closes. Keep the strict price validation below.
    private static final Map<String,String> EXTRA = Map.of(
            "AVGO", "8757d1bd6b1888356c9ef4c4611e01b3c0ff607f",
            "TSLA", "2fabf2bc1dbec007068847b035bb2659df71d751",
            "INTC", "0bda2825119cc97c8f2ef0b7a6ddcd97b8ea7119",
            "C", "8de7d0acdf661127eb30adb3814dc14584d97412");

    // Opt-in, public numeric inputs only. Never use the trading client for research.
    private String input(String symbol) throws Exception {
        String dir = System.getProperty("engine.csv");
        if (dir != null) return Files.readString(Path.of(dir, symbol + "_5m.csv"));
        var uri = URI.create("https://raw.githubusercontent.com/getdata-finance/"
                + symbol.toLowerCase(Locale.ROOT) + "-5m-ohlcv-stocks-historical-data/"
                + PINS.getOrDefault(symbol, EXTRA.get(symbol)) + "/" + symbol + "_5m.csv");
        var response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
                .send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(25)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.body();
    }

    static List<List<Bar>> sessions(String csv) {
        var days = new TreeMap<LocalDate,List<Bar>>();
        Instant last = Instant.MIN;
        for (String line : csv.lines().skip(1).toList()) {
            var p = line.split(",");
            var time = Instant.parse(p[0]);
            if (!time.isAfter(last)) throw new IllegalArgumentException("Misordered data");
            last = time;
            double o = Double.parseDouble(p[1]), h = Double.parseDouble(p[2]), l = Double.parseDouble(p[3]);
            double c = Double.parseDouble(p[4]), v = Double.parseDouble(p[5]);
            if (!(l > 0 && l <= Math.min(o,c) && Math.max(o,c) <= h && Double.isFinite(h)
                    && Double.isFinite(v) && v >= 0)) throw new IllegalArgumentException("Invalid OHLCV");
            var date = time.atZone(ET).toLocalDate();
            days.computeIfAbsent(date, k -> new ArrayList<>()).add(new Bar(time,o,h,l,c,Math.round(v)));
        }
        // Reject incomplete regular sessions. No gap fill and no cross-day horizons.
        days.entrySet().removeIf(e -> {
            if (e.getValue().size() != 78) return true;
            var start = e.getKey().atTime(9,30).atZone(ET).toInstant();
            for (int i=0;i<78;i++)
                if (!start.plusSeconds(300L*i).equals(e.getValue().get(i).timestamp())) return true;
            return false;
        });
        return List.copyOf(days.values());
    }

    private static List<Bar> aggregate(List<List<Bar>> days, int n) {
        var out = new ArrayList<Bar>();
        for (var day : days) {
            for (int i=0;i<day.size();) {
                // Clock-hour buckets, including the 09:30 opening half hour.
                int end = n == 12 && i == 0 ? 6 : i+n;
                var window = day.subList(i,end);
                out.add(new Bar(window.getFirst().timestamp(), window.getFirst().open(),
                        window.stream().mapToDouble(Bar::high).max().orElseThrow(),
                        window.stream().mapToDouble(Bar::low).min().orElseThrow(),
                        window.getLast().close(),window.stream().mapToLong(Bar::volume).sum()));
                i=end;
            }
        }
        return out;
    }

    private static final LocalDate SPLIT = LocalDate.of(2026,8,1);
    private static final int WARMUP = 50;
    private enum Arm { INCUMBENT, INTRADAY, ENGINE_20, COMBINED }

    // Daily reset to 100 with equal dollar weights at the open. Synthetic highs
    // and lows are envelopes only. Never trade or label this series as SPY.
    private static List<Bar> basket(Map<String,List<Bar>> day) {
        List<Bar> index = new ArrayList<>();
        for (int i=0; i<78; i++) {
            double o=0, h=0, l=0, c=0;
            long v=0;
            for (var series : day.values()) {
                var b = series.get(i);
                double scale = 100.0/day.size()/series.getFirst().open();
                o += b.open()*scale;
                h += b.high()*scale;
                l += b.low()*scale;
                c += b.close()*scale;
                v += b.volume();
            }
            index.add(new Bar(day.values().iterator().next().get(i).timestamp(),o,h,l,c,v));
        }
        return index;
    }

    // Scenario labels from observed basket movement only, not live classifier output.
    private static MarketRegime regime(double close) {
        double move = close-100;
        if (Math.abs(move)>=2) return MarketRegime.HIGH_VOLATILITY;
        if (move>=1) return MarketRegime.STRONG_BULL;
        if (move<=-1) return MarketRegime.STRONG_BEAR;
        if (move>=.25) return MarketRegime.WEAK_BULL;
        if (move<=-.25) return MarketRegime.WEAK_BEAR;
        return MarketRegime.RANGE_BOUND;
    }

    static List<Candidate> combined(String symbol, Instant now, MarketRegime regime,
            List<Bar> bars, List<Bar> benchmark, HistoricalReplayBrokerClient broker,
            TradingSignal incumbent, double confidence, List<IntradayEngine.Proposal> proposals,
            StrategyManager manager) {
        var signal = manager.routeRanked(symbol,bars.getLast().close(),regime,incumbent,
                RankedUniverse.pick(symbol,bars,benchmark,regime,false,now));
        assertNotEquals("DEC_ERROR",StrategyManager.decisionCode(signal));
        return signal.toAction().equals("BUY")
                ? List.of(new Candidate(symbol,manager.getActiveStrategy(),manager.rankedScore(),now))
                : List.of();
    }

    private static class Stats {
        final double initial;
        double cash, peak, drawdown, profit, loss, costs;
        int wins, trades, days, active, halted;
        final Map<String,Integer> counts = new TreeMap<>();
        final Map<String,Double> pnl = new TreeMap<>();
        Stats(double initial) { cash = peak = this.initial = initial; }

        void add(Result r, Map<Instant,MarketRegime> regimes) {
            days++;
            if (!r.trades().isEmpty()) active++;
            if (r.halted()) halted++;
            for (double mark : r.equity()) {
                peak = Math.max(peak,mark);
                drawdown = Math.max(drawdown,1-mark/peak);
            }
            double before = cash;
            for (var t : r.trades()) {
                cash += t.net();
                if (t.net()>0) { wins++; profit+=t.net(); }
                else loss-=t.net();
                costs+=t.costs();
                for (String key : List.of("exit."+t.reason(),"source."+t.signal().source(),
                        "regime."+regimes.get(t.signal().asOf()),"symbol."+t.signal().symbol())) {
                    counts.merge(key,1,Integer::sum);
                    pnl.merge(key,t.net(),Double::sum);
                }
                trades++;
            }
            r.rejected().forEach((k,n) -> counts.merge("reject."+k,n,Integer::sum));
            assertEquals(r.cash(),cash,1e-6,"Unreconciled portfolio");
            assertEquals(before,r.equity().getFirst(),1e-6);
            cash = r.cash();
        }

        void report(String key) {
            System.out.printf(Locale.ROOT,"ENGINE %s days=%d active=%d trades=%d wins=%d net=%.2f returnPct=%.3f "
                    +"cost=%.2f maxDDPct=%.3f PF=%s avgNet=%.3f halts=%d%n",
                    key,days,active,trades,wins,cash-initial,100*(cash/initial-1),costs,
                    drawdown*100,loss>0 ? String.format(Locale.ROOT,"%.3f",profit/loss) : "NA",
                    trades>0 ? (cash-initial)/trades : 0,halted);
            var detail = new StringJoiner(" ");
            counts.forEach((k,n) -> detail.add(k+"="+n+(pnl.containsKey(k)
                    ? String.format(Locale.ROOT,"/$%.2f",pnl.get(k)) : "")));
            System.out.println("ENGINE_DETAIL "+key+" "+detail);
        }
    }

    @Test void compare() throws Exception {
        compare("original",PINS.keySet());
        compare("additional",EXTRA.keySet());
    }

    private void compare(String sample, Set<String> names) throws Exception {
        var broker = new HistoricalReplayBrokerClient(Instant.EPOCH);
        // Six complete intervals give the opening high and low without invented minute ticks.
        broker.useFiveMinuteOpening(true);
        var common = new TreeMap<LocalDate,Map<String,List<Bar>>>();
        for (var symbol : new TreeSet<>(names)) {
            var days = sessions(input(symbol));
            assertTrue(days.size()>WARMUP);
            broker.loadBars(symbol,"5Min",aggregate(days,1));
            broker.loadBars(symbol,"15Min",aggregate(days,3));
            broker.loadBars(symbol,"1Hour",aggregate(days,12));
            broker.loadBars(symbol,"1Day",aggregate(days,78));
            for (var day : days.subList(WARMUP,days.size())) {
                var date = day.getFirst().timestamp().atZone(ET).toLocalDate();
                common.computeIfAbsent(date,k -> new TreeMap<>()).put(symbol,day);
            }
        }
        common.values().removeIf(day -> day.size()!=names.size());
        assertTrue(common.firstKey().isBefore(SPLIT) && !common.lastKey().isBefore(SPLIT));
        System.out.printf("ENGINE_DATA equal_weight_basket_not_SPY symbols=%s warmup=%d "
                +"sessions=%d first=%s lateFrom=%s last=%s%n",new TreeSet<>(names),
                WARMUP,common.size(),common.firstKey(),SPLIT,common.lastKey());
        var config = new Config();
        var manager = new StrategyManager(broker,new MultiTimeframeAnalyzer(broker,config),config);
        manager.setNowSupplier(() -> broker.getSimulatedNow().atZone(ET));
        var exits = new ExitComparison();
        var results = new TreeMap<String,Stats>();
        var funnel = new TreeMap<String,Integer>();
        var logs = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("com.trading");
        var level = logs.getLevel();
        try {
            logs.setLevel(ch.qos.logback.classic.Level.ERROR);
            for (var session : common.entrySet()) {
                var date = session.getKey();
                var day = session.getValue();
                var proxy = basket(day);
                var picks = new TreeMap<Instant,Map<String,RankedUniverse.Pick>>();
                var regimes = new TreeMap<Instant,MarketRegime>();
                var signals = new EnumMap<Arm,Map<Instant,List<Candidate>>>(Arm.class);
                for (var arm : Arm.values()) signals.put(arm,new TreeMap<>());
                String split = date.isBefore(SPLIT) ? "early" : "late";
                for (int i=1;i<75;i++) {
                    var now = proxy.get(i).timestamp();
                    var benchmark = List.copyOf(proxy.subList(0,i));
                    var regime = regime(benchmark.getLast().close());
                    regimes.put(now,regime);
                    broker.advanceTo(now);
                    var cycle = new DecisionCycle(now,DecisionCycle.Phase.READY);
                    for (var symbol : day.keySet()) {
                        var bars = List.copyOf(day.get(symbol).subList(0,i));
                        var base = cycle.signal(() -> manager.evaluate(symbol,bars.getLast().close(),0,regime));
                        assertNotEquals("DEC_ERROR",StrategyManager.decisionCode(base));
                        double confidence = manager.getLastSignalConfidence();
                        String key = split+" "+regime+" ";
                        funnel.merge(key+"base."+StrategyManager.decisionCode(base),1,Integer::sum);
                        if (base.toAction().equals("BUY"))
                            signals.get(Arm.INCUMBENT).computeIfAbsent(now,k->new ArrayList<>())
                                    .add(new Candidate(symbol,manager.getActiveStrategy(),confidence,now));
                        var proposals = IntradayEngine.evaluate(bars,benchmark,regime,false);
                        for (var p : proposals) {
                            funnel.merge(key+p.source()+"."+p.reason(),1,Integer::sum);
                            if (p.eligible())
                                signals.get(Arm.INTRADAY).computeIfAbsent(now,k->new ArrayList<>())
                                        .add(new Candidate(symbol,p.source(),p.score(),now));
                        }
                        // Frozen 2.0 selection on identical flat scans. Price equals the closed
                        // reference and the basket contains no hedge instruments.
                        if (base instanceof TradingSignal.Buy) {
                            boolean opening = "ORB".equals(manager.getActiveStrategy());
                            proposals.stream().filter(p -> p.eligible() && (!opening || "ORB".equals(p.source())))
                                    .sorted(Comparator.comparingDouble(IntradayEngine.Proposal::score).reversed()
                                            .thenComparing(IntradayEngine.Proposal::source))
                                    .findFirst().ifPresent(p -> signals.get(Arm.ENGINE_20)
                                            .computeIfAbsent(now,k -> new ArrayList<>()).add(new Candidate(symbol,
                                                    "E2_"+p.source()+" / "+manager.getActiveStrategy(),p.score(),now)));
                        } else if (base.toAction().equals("BUY")) {
                            signals.get(Arm.ENGINE_20).computeIfAbsent(now,k -> new ArrayList<>())
                                    .add(new Candidate(symbol,manager.getActiveStrategy(),confidence,now));
                        }
                        var selected = cycle.signal(() -> combined(symbol,now,regime,bars,benchmark,
                                broker,base,confidence,proposals,manager));
                        signals.get(Arm.COMBINED).computeIfAbsent(now,k->new ArrayList<>()).addAll(selected);
                        if (!selected.isEmpty()) {
                            var pick = RankedUniverse.pick(symbol,bars,benchmark,regime,false,now);
                            if (pick!=null) picks.computeIfAbsent(now,k->new TreeMap<>()).put(symbol,pick);
                        }
                        if (!selected.isEmpty()) funnel.merge(key+"combined.BUY",1,Integer::sum);
                    }
                }
                for (int bps : List.of(10,20)) {
                    var rules = new Rules(4,.25,.01,.014,.015,bps,LocalTime.of(15,45));
                    for (int capital : List.of(500,1000,10000)) for (var arm : Arm.values()) {
                        if (capital<=1000 && (arm==Arm.ENGINE_20 || arm==Arm.COMBINED)) {
                            var tier = com.trading.risk.CapitalTierManager.getParameters(capital);
                            double fraction = com.trading.risk.WholeShareBudget.scanCeiling(
                                    config,capital,capital,capital)/capital;
                            var configured = new Rules(tier.maxPositions(),fraction,.01,.014,.015,bps,LocalTime.of(15,45));
                            String actual = "configured "+arm+" capital="+capital+" bps="+bps;
                            var capStats = results.computeIfAbsent(actual,k->new Stats(capital));
                            if (capStats.days==0 && arm==Arm.COMBINED && bps==10)
                                System.out.println("SCAN_BUDGET "+sample+" amount="+capital
                                        +" fraction="+fraction+" slots="+tier.maxPositions());
                            var funded = replay(date,day,signals.get(arm),capStats.cash,configured);
                            if (arm==Arm.COMBINED) exits.observe(date,split,day,signals.get(arm),
                                    funded,configured,regimes,capital,picks);
                            capStats.add(funded,regimes);
                            // Sensitivity case only. Hold the allocation constant within each model.
                            var small = new Rules(3,.20*(1-.03),.01,.014,.015,bps,LocalTime.of(15,45));
                            String key = "smallerSlots "+arm+" capital="+capital+" bps="+bps;
                            var stats = results.computeIfAbsent(key,k->new Stats(capital));
                            stats.add(replay(date,day,signals.get(arm),stats.cash,small),regimes);
                        }
                        for (String period : List.of(split,"continuous")) {
                            String key = period+" "+arm+" capital="+capital+" bps="+bps;
                            var stats = results.computeIfAbsent(key,k->new Stats(capital));
                            var result = replay(date,day,signals.get(arm),stats.cash,rules);
                            if (period.equals("continuous") && arm==Arm.COMBINED && capital==10000)
                                exits.observe(date,split,day,signals.get(arm),result,rules,regimes,capital,picks);
                            stats.add(result,regimes);
                        }
                    }
                }
            }
        } finally {
            logs.setLevel(level);
        }
        exits.report(sample);
        results.forEach((k,s) -> s.report(sample+" "+k));
        funnel.forEach((k,n) -> System.out.println("ENGINE_FUNNEL "+sample+" "+k+" "+n));
        assertEquals(88,results.size());
        if ("original".equals(sample)) {
            var baseline = results.get("continuous ENGINE_20 capital=1000 bps=10");
            assertEquals(9,baseline.trades);
            assertEquals(.22,baseline.cash-1000,.01);
            assertEquals(-222.56,results.get("continuous ENGINE_20 capital=10000 bps=10").cash-10000,.01);
        }
        assertTrue(results.get("continuous COMBINED capital=10000 bps=10").trades > 0);
        for (var r : results.values()) assertTrue(Double.isFinite(r.cash) && r.days > 0);
    }
}
