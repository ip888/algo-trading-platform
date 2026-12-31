package com.trading.backtest;

import com.trading.analysis.*;
import com.trading.analysis.MarketRegimeDetector.VolatilitySource;
import com.trading.api.model.Bar;
import com.trading.config.Config;
import com.trading.strategy.*;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import static com.trading.backtest.SessionSimulator.ET;
import static org.junit.jupiter.api.Assertions.*;

/** Identical closed-bar routing for the frozen 2.3 grid and the 2.4 comparisons. */
final class EtfSignalTape {
    private static final Set<String> LONGS=Set.of("XLF","XLE","XLP","XOP","URA","OIH","QQQ","GLD","SPY");
    record Observation(RankedUniverse.Pick pick, boolean routed, String route) {}
    record Day(Map<Instant,String> modes,List<Observation> tape) {}
    final Set<String> names;
    private final HistoricalReplayBrokerClient broker;
    private final MarketRegimeDetector detector;
    private final StrategyManager manager;
    private final LocalTime cutoff;
    private final Config config;

    EtfSignalTape(EtfMinutes data,Config config,LocalTime cutoff) {
        this.cutoff=cutoff;
        this.config=config;
        names=new TreeSet<>(config.getMainBullishSymbols());
        names.retainAll(LONGS);
        assertTrue(names.containsAll(List.of("XLE","XLF","XLP","SPY")));
        broker=data.broker();
        detector=new MarketRegimeDetector(broker,config,null);
        detector.setNowSupplier(broker::getSimulatedNow);
        manager=new StrategyManager(broker,new MultiTimeframeAnalyzer(broker,config),config);
        manager.setNowSupplier(()->broker.getSimulatedNow().atZone(ET));
    }

    Day scan(Map<String,List<Bar>> day, Consumer<String> count) {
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
            count.accept(reading.volatilitySource().name());
            // Use only actual proxy observations, never synthesize availability or
            // treat one-share realized fallback scans as ordinary long admissions.
            if (!decision.admits(mode) || reading.volatilitySource()!=VolatilitySource.VIXY_PROXY) {
                count.accept("excluded"); continue;
            }
            count.accept(mode.name());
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
        return new Day(modes,tape);
    }
}
