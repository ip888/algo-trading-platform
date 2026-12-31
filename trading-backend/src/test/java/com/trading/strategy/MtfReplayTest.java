package com.trading.strategy;

import com.trading.analysis.*;
import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import com.trading.backtest.HistoricalReplayBrokerClient;
import com.trading.config.Config;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MtfReplayTest {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final Map<String,String> PINS = Map.of(
        "AAPL", "73b45457ea28a5cf8795e3252a7a82724aae6bfb",
        "NVDA", "6e7a209ab703f424a1f445f02bd7d217159dc5d9",
        "META", "59af2935cdb80daf15ced94cfd5bf457d9d999e1",
        "MSFT", "44fd54ed2e95a257a251337fe711f0940202223b",
        "AMD", "ba5c3595fd8f4e5aa482599b783b96d68c84a200");

    // Opt-in, public numeric inputs only. Never use the trading client for research.
    private String input(String symbol) throws Exception {
        String dir = System.getProperty("mtf.csv");
        if (dir != null) return Files.readString(Path.of(dir, symbol + "_5m.csv"));
        var uri = URI.create("https://raw.githubusercontent.com/getdata-finance/"
                + symbol.toLowerCase(Locale.ROOT) + "-5m-ohlcv-stocks-historical-data/"
                + PINS.get(symbol) + "/" + symbol + "_5m.csv");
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

    static class Stats {
        int raw, n, wins;
        double sum, worst = Double.POSITIVE_INFINITY;
        final Set<String> dates = new TreeSet<>();
        void add(String date, boolean buy, double gross) {
            if (!buy) return;
            raw++;
            if (!dates.add(date)) return; // at most one opportunity per ticker per day per arm
            n++;
            sum += gross;
            if (gross > 10) wins++;
            worst = Math.min(worst,gross-10);
        }
        String summary() {
            return n == 0 ? "none" : String.format(Locale.ROOT,
                "signals=%d first=%d wins10=%d gross=%.2f net10=%.2f net20=%.2f worst10=%.2f",
                raw,n,wins,sum/n,sum/n-10,sum/n-20,worst);
        }
    }

    // Offline smoke path for ordinary CI. The historical path is explicitly requested.
    private static List<List<Bar>> fixture() {
        var days = new ArrayList<List<Bar>>();
        var date = LocalDate.of(2026,3,2);
        while (days.size() < 70) {
            var start = date.atTime(9,30).atZone(ET).toInstant();
            date = date.plusDays(1);
            if (start.atZone(ET).getDayOfWeek().getValue() > 5) continue;
            var bars = new ArrayList<Bar>();
            for (int i=0;i<78;i++) {
                double t = days.size()+i/78.0;
                double p = 100 + .15*t + Math.sin(t) + .2*Math.sin(12*t);
                bars.add(new Bar(start.plusSeconds(300L*i),p,p+.1,p-.1,p,1000));
            }
            days.add(bars);
        }
        return days;
    }

    // Research only. All features use observations completed before the next open.
    private static void compareEntries(Map<String,Stats> out, HistoricalReplayBrokerClient broker,
            Config config, MarketRegime regime, String symbol, String split, LocalDate date,
            double price, double gross, boolean incumbent) {
        if (regime != MarketRegime.RANGE_BOUND && regime != MarketRegime.WEAK_BEAR) return;
        var daily = broker.getMarketHistory(symbol,100);
        var q = broker.getBars(symbol,"15Min",50);
        var hour = broker.getBars(symbol,"1Hour",50);
        var closes = daily.stream().map(Bar::close).toList();
        var line = MACDStrategy.lines(closes);
        var last = daily.getLast();
        double avgVol = daily.subList(daily.size()-21,daily.size()-1).stream()
                .mapToLong(Bar::volume).average().orElseThrow();
        boolean eligible = regime != MarketRegime.WEAK_BEAR || !config.isRegimeStrictRoutingEnabled()
                || config.getMomentumAssets().contains(symbol);
        boolean dailyOk = eligible && price >= last.close()*.995 && last.volume() >= .7*avgVol
                && price >= average(daily,50,0)
                && (price >= average(daily,20,0) || average(daily,20,0) >= average(daily,20,1));
        boolean aligned = price > average(q,20,0) && price < 1.03*average(q,20,0)
                && hour.getLast().close() >= average(hour,20,0);
        double hist = line.current()-line.signal(), previous = line.previous()-line.previousSignal();
        double rsi = RSIStrategy.calculateRSI(closes,14);
        boolean scaled = dailyOk && aligned && previous > 0 && hist > previous && hist/last.close() > .001
                && rsi >= 35 && rsi <= 65;
        boolean recovery = dailyOk && aligned && q.get(q.size()-2).close() <= average(q,20,1)
                && price > q.get(q.size()-2).high() && rsi >= 35 && rsi <= 65;
        boolean retest = dailyOk && aligned && hist > 0 && previous > 0
                && q.getLast().low() <= average(q,20,0) && q.getLast().close() > q.getLast().open();
        var arms = Map.of("alignedLive",incumbent && aligned, "scaled",scaled, "recovery",recovery,
                "retest",retest, "extra",!incumbent && (scaled || recovery || retest));
        arms.forEach((name,buy) -> out.computeIfAbsent(regime+" "+split+" "+name,
                k -> new Stats()).add(symbol+date,buy,gross));
    }

    private static double average(List<Bar> bars, int n, int offset) {
        int end = bars.size()-offset;
        return bars.subList(end-n,end).stream().mapToDouble(Bar::close).average().orElseThrow();
    }

    @Test void compare() throws Exception {
        boolean historical = true || Boolean.getBoolean("mtf.audit") || System.getProperty("mtf.csv") != null;
        var config = new Config();
        assertTrue(config.isMtfDirectBuyDisabled());
        var logs = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("com.trading");
        var level = logs.getLevel();
        var results = new TreeMap<String,Stats>();
        var counts = new TreeMap<String,Integer>();
        try {
            logs.setLevel(ch.qos.logback.classic.Level.ERROR);
            for (String symbol : new TreeSet<>(historical ? PINS.keySet() : Set.of("MSFT"))) {
                var days = historical ? sessions(input(symbol)) : fixture();
                assertTrue(days.size() > 60);
                if (historical) System.out.printf("TAPE %s days=%d start=%s end=%s%n",symbol,days.size(),
                        days.get(50).getFirst().timestamp(),days.getLast().getLast().timestamp());
                var broker = new HistoricalReplayBrokerClient(Instant.EPOCH);
                broker.loadBars(symbol,"5Min",aggregate(days,1));
                broker.loadBars(symbol,"15Min",aggregate(days,3));
                broker.loadBars(symbol,"1Hour",aggregate(days,12));
                broker.loadBars(symbol,"1Day",aggregate(days,78));
                for (var regime : List.of(MarketRegime.RANGE_BOUND, MarketRegime.WEAK_BULL,
                        MarketRegime.STRONG_BULL, MarketRegime.WEAK_BEAR,
                        MarketRegime.STRONG_BEAR, MarketRegime.HIGH_VOLATILITY)) {
                    var mtf = new MultiTimeframeAnalyzer(broker,config);
                    var base = new StrategyManager(broker,mtf,config);
                    var free = new StrategyManager(broker,null,config);
                    for (var m : List.of(base,free)) m.setNowSupplier(() -> broker.getSimulatedNow().atZone(ET));
                    for (var day : days.subList(50,days.size())) {
                        for (int i=27;i<=63;i+=3) { // 11:45 to 14:45 ET, outside ORB
                            var time = day.get(i).timestamp();
                            broker.advanceTo(time);
                            double price = day.get(i-1).close();
                            var cycle = new DecisionCycle(time,DecisionCycle.Phase.READY);
                            var a = cycle.signal(() -> base.evaluate(symbol,price,0,regime));
                            var b = cycle.signal(() -> free.evaluate(symbol,price,0,regime));
                            var audit = base.lastMtfAudit();
                            if (regime == MarketRegime.STRONG_BEAR || regime == MarketRegime.HIGH_VOLATILITY) {
                                assertNull(audit);
                                for (var result : List.of(a,b)) {
                                    assertNotEquals("DEC_ERROR", StrategyManager.decisionCode(result));
                                    assertNotEquals("DEC_BUY", StrategyManager.decisionCode(result));
                                }
                                counts.merge(regime + " " + StrategyManager.decisionCode(a),1,Integer::sum);
                                continue;
                            }
                            assertNotNull(audit);
                            assertNotEquals(MtfEntryAudit.Outcome.ERROR,audit.outcome());
                            assertNotEquals(MtfEntryAudit.Route.UNAVAILABLE,audit.route());
                            assertNotEquals("DEC_ERROR", StrategyManager.decisionCode(b));
                            assertNotEquals("DEC_ERROR", StrategyManager.decisionCode(a));
                            boolean live = a instanceof TradingSignal.Buy;
                            boolean next = audit.outcome() == MtfEntryAudit.Outcome.BUY;
                            boolean unfiltered = b instanceof TradingSignal.Buy;
                            assertEquals(unfiltered, next || audit.outcome() == MtfEntryAudit.Outcome.FILTERED_BUY,
                                    "Shadow strategy and independently clocked reference diverged");
                            String decision = StrategyManager.decisionCode(a);
                            counts.merge(regime + " " + decision,1,Integer::sum);
                            if (unfiltered && !live) counts.merge(regime+" missed "+decision,1,Integer::sum);
                            if (next && !live) counts.merge(regime+" gained "+audit.route(),1,Integer::sum);
                            if (!next && live) counts.merge(regime+" lost "+audit.route(),1,Integer::sum);
                            // First possible next open to the close of the following 12 bars.
                            double gross = (day.get(i+11).close()/day.get(i).open()-1)*10000;
                            var date = time.atZone(ET).toLocalDate();
                            String split = date.isBefore(LocalDate.of(2026,8,1)) ? "early" : "late";
                            compareEntries(results,broker,config,regime,symbol,split,date,price,gross,live);
                            var arms = Map.of("live",live,"candidate",next,"free",unfiltered,
                                    "added",next && !live,"removed",live && !next,
                                    "blocked",unfiltered && !live);
                            arms.forEach((name,buy) -> results.computeIfAbsent(regime+" "+split+" "+name,
                                    k -> new Stats()).add(symbol+date,buy,gross));
                        }
                    }
                }
            }
        } finally {
            logs.setLevel(level);
        }
        if (!historical) {
            assertEquals(20 * 13 * 6, counts.entrySet().stream().filter(e -> e.getKey().split(" ")[1].startsWith("DEC_"))
                    .mapToInt(Map.Entry::getValue).sum());
            return;
        }
        counts.forEach((k,v) -> System.out.println("FUNNEL "+k+" "+v));
        results.forEach((k,v) -> System.out.println("AUDIT "+k+" "+v.summary()));
        assertTrue(results.values().stream().anyMatch(s -> s.n > 0));
    }
}
