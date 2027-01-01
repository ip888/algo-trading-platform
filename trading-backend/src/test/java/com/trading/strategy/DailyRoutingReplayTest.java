package com.trading.strategy;

import com.trading.analysis.*;
import com.trading.api.model.Bar;
import com.trading.backtest.HistoricalReplayBrokerClient;
import com.trading.config.Config;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Public daily bars only. No broker credentials, sidecar calls or order methods. */
class DailyRoutingReplayTest {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final String SOURCE = "https://raw.githubusercontent.com/YidongEric/quant_strategy/"
            + "c8c8d173fea1fa1d238c8a9dbc0151d7d4c53e14/time-series-model/etf_data/";
    private static final List<String> SYMBOLS = List.of("SPY","XLK","XLF","XLE","XLV","XLI","XLC","XLU","XLB");

    private List<Bar> load(HttpClient client, String symbol) throws Exception {
        var url = URI.create(SOURCE + symbol + "_data.csv");
        var response = client.send(HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(30)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode());
        var rows = new ArrayList<Bar>();
        for (String line : response.body().lines().skip(1).toList()) {
            var f = line.split(",");
            var time = LocalDate.parse(f[0].substring(0,10)).atStartOfDay(ET).toInstant();
            var bar = new Bar(time,Double.parseDouble(f[1]),Double.parseDouble(f[2]),
                    Double.parseDouble(f[3]),Double.parseDouble(f[4]),Long.parseLong(f[5]));
            assertTrue(rows.isEmpty() || rows.getLast().timestamp().isBefore(time));
            assertTrue(bar.low()>0 && bar.low() <= Math.min(bar.open(),bar.close()) + 1e-6
                    && bar.high()+1e-6 >= Math.max(bar.open(),bar.close()) && bar.volume()>0);
            rows.add(bar);
        }
        return rows;
    }

    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="routing.audit", matches="true")
    @Test void compareDaily() throws Exception {
        var broker = new HistoricalReplayBrokerClient(Instant.EPOCH);
        var tapes = new TreeMap<String,Map<Instant,Bar>>();
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
            for (var symbol : SYMBOLS) {
                var rows = load(client,symbol);
                broker.loadBars(symbol,"1Day",rows);
                var byTime = new TreeMap<Instant,Bar>();
                rows.forEach(b -> byTime.put(b.timestamp(),b));
                tapes.put(symbol,byTime);
            }
        }
        var config = new Config();
        var detector = new MarketRegimeDetector(broker,config,null);
        detector.setNowSupplier(broker::getSimulatedNow);
        var manager = new StrategyManager(broker,null,config);
        manager.setNowSupplier(() -> broker.getSimulatedNow().atZone(ET));
        var momentum = new MomentumStrategy(config);
        var macd = new MACDStrategy();
        var mean = new MeanReversionStrategy();
        var totals = new TreeMap<String,MtfReplayTest.Stats>();
        var regimes = new TreeMap<String,Integer>();
        // Historical affordability illustration using the supplied opening prices.
        // The files may be split adjusted. Do not use them as live quotes or fills.
        var eligibleNames = new TreeSet<>(config.getMainBullishSymbols());
        eligibleNames.retainAll(SYMBOLS);
        var coverage = new TreeMap<String,Map<String,Integer>>();
        var dates = new TreeMap<String,Integer>();
        var log = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("com.trading");
        var previous = log.getLevel();
        try {
            log.setLevel(ch.qos.logback.classic.Level.ERROR);
            for (var time : tapes.get("SPY").keySet()) {
                var date = time.atZone(ET).toLocalDate();
                if (date.getYear() < 2020) continue;
                var cut = date.atTime(9,30).atZone(ET).toInstant();
                broker.advanceTo(cut);
                // Controlled proxy availability. Its price must never be interpreted as a VIX index.
                broker.loadBars("VIXY","1Min",List.of(new Bar(cut.minusSeconds(60),9,9,9,9,100)));
                var scan = detector.getCurrentRegime();
                assertEquals(MarketRegimeDetector.VolatilitySource.VIXY_PROXY,scan.volatilitySource());
                var policy = EntryRegimePolicy.resolve(scan,config.getMinRegimeConfidence());
                assertTrue(policy.known());
                var regime = policy.regime();
                regimes.merge(regime.name(),1,Integer::sum);
                String split = date.getYear()<2024 ? "2020-23 " : "2024-25 ";
                if (date.getYear()>=2024) {
                    for (int amount : List.of(500,1000)) {
                        double budget = com.trading.risk.WholeShareBudget.scanCeiling(config,amount,amount,amount);
                        String segment = amount+" "+regime;
                        dates.merge(segment,1,Integer::sum);
                        var fit = coverage.computeIfAbsent(segment,k -> new TreeMap<>());
                        for (String name : eligibleNames) {
                            var quote = tapes.get(name).get(time);
                            assertNotNull(quote);
                            if (quote.open()*1.001 <= budget) fit.merge(name,1,Integer::sum);
                        }
                    }
                }
                for (String symbol : SYMBOLS) {
                    var bars = broker.getMarketHistory(symbol,100);
                    assertEquals(100,bars.size());
                    var closes = bars.stream().map(Bar::close).toList();
                    double price = closes.getLast();
                    var current = tapes.get(symbol).get(time);
                    assertNotNull(current);
                    var cycle = DecisionCycle.at(cut,policy);
                    var routed = cycle.signal(() -> manager.evaluate(symbol,price,0,regime));
                    assertNotEquals("DEC_ERROR",StrategyManager.decisionCode(routed));
                    var arms = Map.of("Momentum",momentum.evaluateWithHistory(symbol,price,0,closes),
                            "WeakMomentum",momentum.evaluateWeakBull(symbol,price,0,closes),
                            "MACD20",macd.evaluateWithHistory(symbol,price,0,closes,.20),
                            "Mean",mean.evaluateWithHistory(symbol,price,0,closes),
                            "Routed",routed, "Routed_"+regime,routed);
                    double gross = 10000*(current.close()/current.open()-1);
                    arms.forEach((arm,signal) -> totals.computeIfAbsent(split+arm,k->new MtfReplayTest.Stats())
                            .add(symbol+date,signal instanceof TradingSignal.Buy,gross));
                }
            }
        } finally {
            log.setLevel(previous);
        }
        assertTrue(regimes.values().stream().mapToInt(Integer::intValue).sum()>1200);
        coverage.forEach((k,v) -> System.out.println("ETF_FIT "+k+" days="+dates.get(k)
                +" candidates="+eligibleNames+" within="+v));
        System.out.println("DAILY regimes "+regimes);
        totals.forEach((k,v) -> System.out.println("DAILY "+k+" "+v.summary()));
    }
}
