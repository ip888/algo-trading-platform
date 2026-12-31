package com.trading.backtest;

import com.trading.analysis.*;
import com.trading.analysis.MarketRegimeDetector.*;
import com.trading.api.model.Bar;
import com.trading.config.Config;
import com.trading.exits.AdaptiveExitEngine.Policy;
import com.trading.risk.*;
import com.trading.strategy.*;
import com.trading.strategy.SmallAccountEngine.Entry;
import com.trading.backtest.JointBooks.Period;
import java.time.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static com.trading.backtest.JointBooks.*;
import static com.trading.backtest.SessionSimulator.*;
import static org.junit.jupiter.api.Assertions.*;

/** Predefined chronological ETF comparison. Runs without any broker connection. */
@EnabledIfSystemProperty(named="etf.csv",matches=".+")
class SmallAccountStudyTest {
    private static final Set<String> LONGS=Set.of("XLF","XLE","XLP","XOP","URA","OIH","QQQ","GLD","SPY");
    private static final LocalDate FIRST=LocalDate.of(2024,10,1);
    private final JointBooks results=new JointBooks();
    private final Map<String,Integer> coverage=new TreeMap<>();
    private final Config config = new Config();
    private final LocalTime flatten = LocalTime.parse(config.getEodExitTime());
    private final LocalTime cutoff = flatten.minusMinutes(config.getMainEodEntryCutoffMinutes());
    private record Observation(RankedUniverse.Pick pick, boolean routed, String route) {}
    private boolean forward;
    private Period period(LocalDate date) {
        if (forward) return date.isBefore(LocalDate.of(2025,10,1)) ? Period.FIT :
                date.isBefore(LocalDate.of(2026,1,1)) ? Period.VALIDATE : Period.TEST;
        return date.isBefore(LocalDate.of(2025,1,1)) ? Period.FIT :
                date.isBefore(LocalDate.of(2025,3,1)) ? Period.VALIDATE : Period.TEST;
    }

    @Test void compareInitial() throws Exception { compare(); }

    @Test @EnabledIfSystemProperty(named="etf.forward",matches="true")
    void compareForward() throws Exception {
        forward=true;
        compare();
    }

    private void compare() throws Exception {
        var log=(ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("com.trading");
        var original=log.getLevel();
        try {
            log.setLevel(ch.qos.logback.classic.Level.ERROR);
            var path=Path.of(System.getProperty("etf.csv"));
            run(forward ? EtfMinutes.read(path,YearMonth.of(2024,7),YearMonth.of(2026,4)) : EtfMinutes.read(path));
        } finally { log.setLevel(original); }
    }

    private void run(EtfMinutes data) throws Exception {
        data.history.forEach((s,days)->System.out.println("ETF23_SERIES "+s+" sessions="+days.size()
                +" incomplete="+data.rejected.getOrDefault(s,0)));
        var names=new TreeSet<>(config.getMainBullishSymbols());
        names.retainAll(LONGS);
        assertTrue(names.containsAll(List.of("XLE","XLF","XLP","SPY")));
        var broker=data.broker();
        var detector=new MarketRegimeDetector(broker,config,null);
        detector.setNowSupplier(broker::getSimulatedNow);
        var manager=new StrategyManager(broker,new MultiTimeframeAnalyzer(broker,config),config);
        manager.setNowSupplier(()->broker.getSimulatedNow().atZone(ET));
        var grid=new ArrayList<Pair>();
        for (var entry:Entry.values()) for(var exit:SmallAccountEngine.EXITS) grid.add(new Pair(entry,exit));
        // The extension is fully prespecified. All three periods are forward checks.
        Pair chosen=forward ? new Pair(Entry.QUALITY,Policy.PROTECTED_SHORT) : null;
        boolean locked=forward;
        if (forward) System.out.println("ETF23_FORWARD_LOCK "+chosen);
        for (var session:data.days.entrySet()) {
            var date=session.getKey();
            if (date.isBefore(forward ? LocalDate.of(2025,6,1) : FIRST)) continue;
            var p=period(date);
            if (!locked && p!=Period.FIT) {
                chosen=results.select(grid).orElse(null);
                locked=true;
                System.out.println("ETF23_LOCK "+chosen);
            }
            var day=new TreeMap<>(session.getValue());
            day.keySet().retainAll(names);
            if (!day.containsKey("SPY")) { count(p+" noSPY"); continue; }
            for (String s:day.keySet()) count(p+" session "+s);
            var modes=new TreeMap<Instant,String>();
            List<Observation> tape=new ArrayList<>();
            var spy=day.get("SPY");
            for (int i=7;i<75;i++) {
                var now=spy.get(i).timestamp();
                if (!now.atZone(ET).toLocalTime().isBefore(cutoff)) break;
                broker.advanceTo(now);
                var reading=detector.getCurrentRegime();
                var decision=EntryRegimePolicy.resolve(reading,config.getMinRegimeConfidence());
                var mode=decision.regime();
                count(p+" "+reading.volatilitySource());
                // Use only actual proxy observations, never synthesize availability or
                // treat one-share realized fallback scans as ordinary long admissions.
                if (!decision.admits(mode) || reading.volatilitySource()!=VolatilitySource.VIXY_PROXY) {
                    count(p+" excluded"); continue;
                }
                count(p+" "+mode);
                modes.put(now,mode.name());
                manager.setLatestVix(reading.vix());
                var cycle=new DecisionCycle(now,DecisionCycle.Phase.READY);
                var benchmark=List.copyOf(spy.subList(0,i));
                for (String symbol:day.keySet()) {
                    var bars=List.copyOf(day.get(symbol).subList(0,i));
                    double mark=bars.getLast().close();
                    var pick=RankedUniverse.pick(symbol,bars,benchmark,mode,false,now);
                    var signal=cycle.signal(()->manager.routeRanked(symbol,mark,mode,
                            manager.evaluate(symbol,mark,0,mode),pick));
                    assertNotEquals("DEC_ERROR",StrategyManager.decisionCode(signal));
                    if (pick!=null && pick.best().isPresent())
                        tape.add(new Observation(pick,signal instanceof TradingSignal.Buy,manager.getActiveStrategy()));
                }
            }
            // Validation and test are always reported for the baseline. If selection
            // lacks support there is no replacement winner on those periods.
            // Post-selection attribution only. Cross each locked leg with the baseline.
            // These controls never participate in selection or the promotion decision.
            var policies=new LinkedHashSet<Pair>();
            if (forward) {
                for (var filter:List.of(Entry.ROUTED,Entry.QUALITY))
                    for (var exit:List.of(Policy.PROTECTED20,Policy.PROTECTED_SHORT,Policy.SHORT_TARGET))
                        policies.add(new Pair(filter,exit));
            } else if (p==Period.FIT) policies.addAll(grid);
            else {
                policies.add(BASE);
                if (chosen!=null) {
                    policies.add(chosen);
                    policies.add(new Pair(BASE.entry(),chosen.exit()));
                    policies.add(new Pair(chosen.entry(),BASE.exit()));
                }
            }
            for (int capital:CAPITALS) for (int bps:COSTS) for (Pair policy:policies) {
                var book=results.book(p,capital,bps,policy);
                var tier=CapitalTierManager.getParameters(book.cash);
                double ceiling=WholeShareBudget.scanCeiling(config,book.cash,book.cash,book.cash);
                var rules=new Rules(tier.maxPositions(),ceiling/book.cash,.01,.014,.015,bps,flatten);
                var limits=new Controls(config.getSmartCapitalReservePercent(),tier.minPositionValue(),cutoff,
                        Duration.ofMillis(config.getPostLossCooldownMs()),Duration.ofMinutes(15));
                var signals=new TreeMap<Instant,List<Candidate>>();
                for (var o:tape) {
                    var pick=o.pick();
                    for(var s:SmallAccountEngine.setups(pick,pick.regime(),pick.end(),o.routed(),o.route(),
                            pick.reference(),ceiling,config.getEngineFrictionBps())) {
                        if (s.entry()==policy.entry())
                            signals.computeIfAbsent(pick.end(),k->new ArrayList<>()).add(new Candidate(
                                    pick.symbol(),s.family(),s.score(),pick.end()));
                    }
                }
                var replay=replay(date,day,signals,book.cash,rules,policy.exit(),limits);
                book.add(replay,modes);
                assertEquals(book.cash-capital,book.gains-book.losses,.000001);
                assertTrue(book.cash>0 && Double.isFinite(book.cash));
            }
        }
        verifySummary();
        System.out.println("ETF23_DATA "+coverage);
        boolean eligible=chosen!=null;
        if (chosen!=null) for(var stage:Period.values()) eligible &= results.passes(stage,chosen);
        System.out.println("ETF23_PROMOTION "+(eligible ? "REVIEW" : "RETAIN_BASELINE"));
        for (var e:results.books.entrySet()) {
            Key k=e.getKey();
            Book b=e.getValue();
            System.out.println("ETF23_BOOK "+k.period()+" "+k.capital()+" "+k.bps()+" "+k.pair()+" "+b.summary(k.capital()));
            if ((forward || k.period()!=Period.FIT) && k.bps()==10)
                System.out.println("ETF23_DETAIL "+k.period()+" "+k.capital()+" "+k.pair()+" "+b.counts+" "+b.pnl);
            assertTrue(b.daily.size()>=25,"Too few sessions for "+k);
        }
        for(var p:Period.values()) {
            assertTrue(results.book(p,500,10,BASE).daily.size()>=25);
            if (chosen==null) continue;
            System.out.println("ETF23_PASS "+p+" "+results.passes(p,chosen));
            for(int c:CAPITALS) for(int b:COSTS) {
                var trial=results.book(p,c,b,chosen);
                var control=results.book(p,c,b,BASE);
                var ci=interval(trial.daily,control.daily);
                System.out.printf(Locale.ROOT,"ETF23_DIFF %s %d %d delta=%.4f lower=%.4f upper=%.4f%n",
                        p,c,b,trial.cash-control.cash,ci[0],ci[1]);
            }
        }
    }
    // Historical regression only. Selection and all fills are complete before
    // loading expected values. Never use expected outcomes as model inputs.
    private void verifySummary() throws Exception {
        String study=forward ? "forward" : "initial";
        var expected=new HashSet<String>();
        var actual=new TreeMap<String,Book>();
        results.books.forEach((key,b)->actual.put(key.period()+","+key.capital()+","+key.bps()+","+key.pair(),b));
        for(String line:java.nio.file.Files.readAllLines(Path.of("research","etf_results.csv"))) {
            String[] f=line.split(",");
            if (!f[0].equals(study)) continue;
            String key=String.join(",",Arrays.copyOfRange(f,1,5));
            assertTrue(expected.add(key));
            Book b=actual.get(key);
            assertNotNull(b,key);
            assertEquals(Integer.parseInt(f[5]),b.daily.size(),key);
            assertEquals(Integer.parseInt(f[6]),b.trades,key);
            assertEquals(Integer.parseInt(f[7]),b.active,key);
            assertEquals(Integer.parseInt(f[8]),b.wins,key);
            assertEquals(Double.parseDouble(f[9]),b.cash-Integer.parseInt(f[2]),.0001,key);
            assertEquals(Double.parseDouble(f[10]),b.drawdown,.0001,key);
            assertEquals(Double.parseDouble(f[11]),b.costs,.0001,key);
        }
        assertEquals(expected,actual.keySet());
    }

    private void count(String key) { coverage.merge(key,1,Integer::sum); }
}
