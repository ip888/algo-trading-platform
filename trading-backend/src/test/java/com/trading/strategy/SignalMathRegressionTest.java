package com.trading.strategy;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.config.Config;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SignalMathRegressionTest {
    private static List<Double> vector() {
        return IntStream.range(0,75).mapToObj(i -> 100.0 + (i*7 % 17) + i/9).toList();
    }

    @Test void commonSeedMatchesIndependentFullSeriesReference() {
        var x = vector();
        var a = MACDStrategy.lines(x);
        assertEquals(.28120051144451,a.previous(),1e-10);
        assertEquals(.41239758902816,a.current(),1e-10);
        assertEquals(.64029870540817,a.previousSignal(),1e-10);
        assertEquals(.59471848213217,a.signal(),1e-10);
        var b = MACDStrategy.lines(x.subList(0,74));
        assertEquals(b.current(),a.previous());
        assertEquals(b.signal(),a.previousSignal());
        assertEquals(50.99380400296109,RSIStrategy.calculateRSI(x,14),1e-10);
    }

    @Test void positiveNeedsTwoBarsAndHeldCrossoverStillExits() {
        var prices = new ArrayList<>(Collections.nCopies(40,100.0));
        var macd = new MACDStrategy();
        prices.add(104.);
        assertEquals(StrategyGate.MACD_FIRST_POSITIVE,StrategyGate.classify(StrategyGate.Family.MACD,
                macd.evaluateWithHistory("TEST",104,0,prices,.20)));
        prices.add(106.);
        assertInstanceOf(TradingSignal.Buy.class,macd.evaluateWithHistory("TEST",106,0,prices,.20));
        assertInstanceOf(TradingSignal.Hold.class,macd.evaluateWithHistory("TEST",106,1,prices,.20));
        prices.add(80.);
        assertInstanceOf(TradingSignal.Sell.class,macd.evaluateWithHistory("TEST",80,1,prices,.20));
    }

    @Test void tenReturnsUseElevenCloses() {
        var x = new ArrayList<>(Collections.nCopies(60,100.));
        x.set(49,98.);
        x.set(50,103.);
        var g = new MomentumStrategy().diagnoseWeakBull(100,x);
        assertEquals(100./98.-1,g.momentum(),1e-12);
        assertTrue(g.hasPositiveMomentum());
    }

    @Test void flatBandAndIncompleteSlopeDoNotCreateBuy() {
        var strategy = new MeanReversionStrategy();
        var flat = new ArrayList<>(Collections.nCopies(54,100.));
        assertInstanceOf(TradingSignal.Hold.class,strategy.evaluateWithHistory("TEST",100,0,flat));
        flat.set(53,99.);
        assertInstanceOf(TradingSignal.Hold.class,strategy.evaluateWithHistory("TEST",90,0,flat));
        flat.addFirst(95.);
        assertInstanceOf(TradingSignal.Buy.class,strategy.evaluateWithHistory("TEST",90,0,flat));
        flat.set(0,110.);
        assertInstanceOf(TradingSignal.Hold.class,strategy.evaluateWithHistory("TEST",90,0,flat));
    }

    @Test void strictRegimeAndMacdRejectionHaveDifferentEvidence() {
        var manager = new StrategyManager(null,null,new Config());
        var x = vector();
        manager.evaluateWithHistory("SPY",x.getLast(),0,x,MarketRegime.WEAK_BEAR);
        assertTrue(manager.entryGates().contains(StrategyGate.WEAK_BEAR_STRICT));
        var inverse = new StrategyManager(null,null,new Config());
        inverse.evaluateWithHistory("SH",x.getLast(),0,x,MarketRegime.WEAK_BEAR);
        assertEquals(Set.of(StrategyGate.MACD_NONPOSITIVE),inverse.entryGates());
    }

    @Test void macdFallbackMustPassVolumeAndTraceIsClearedOnNextEvaluation() {
        var clock = java.time.Instant.parse("2026-12-30T18:00:00Z");
        var broker = new com.trading.backtest.HistoricalReplayBrokerClient(clock);
        var bars = IntStream.range(0,100).mapToObj(i -> {
            double price = 100 + (i%2==1 ? 3 : -3) + Math.max(0,i-95)*.5;
            return new com.trading.api.model.Bar(clock.minusSeconds((100L-i)*86400),
                    price,price,price,price,i == 99 ? 10 : 1000);
        }).toList();
        broker.loadBars("SPY","1Day",bars);
        var manager = new StrategyManager(broker,null,new Config());
        manager.setNowSupplier(() -> clock.atZone(java.time.ZoneId.of("America/New_York")));
        var blocked = manager.evaluate("SPY",105,0,MarketRegime.RANGE_BOUND);
        assertEquals("DEC_VOLUME_VETO",StrategyManager.decisionCode(blocked));
        assertEquals(Set.of(StrategyGate.MEAN_WAIT,StrategyGate.MACD_BUY,StrategyGate.VOLUME_LOW),manager.entryGates());
        manager.evaluate("SPY",105,0,MarketRegime.WEAK_BEAR);
        assertEquals(Set.of(StrategyGate.WEAK_BEAR_STRICT),manager.entryGates());
    }

    @Test void alternateEntryPathsRespectRegimeAndResetBetweenCalls() {
        var manager = new StrategyManager(null,null,new Config());
        for (var regime : MarketRegime.values()) {
            for (var candidate : List.<TradingSignal>of(new TradingSignal.Buy("test"),
                    new TradingSignal.ScalpBuy("test",1,2))) {
                var result = manager.enforceEntryRules(candidate,"SPY",regime);
                if (regime == MarketRegime.WEAK_BEAR || regime == MarketRegime.STRONG_BEAR
                        || regime == MarketRegime.HIGH_VOLATILITY)
                    assertInstanceOf(TradingSignal.Hold.class,result);
                if (regime != MarketRegime.WEAK_BEAR && regime != MarketRegime.STRONG_BEAR)
                    assertInstanceOf(TradingSignal.Hold.class,manager.enforceEntryRules(candidate,"SH",regime));
                assertSame(candidate,manager.enforceEntryRules(candidate,"NVDA",MarketRegime.WEAK_BEAR));
                assertSame(candidate,manager.enforceEntryRules(candidate,"SH",MarketRegime.WEAK_BEAR));
                assertInstanceOf(TradingSignal.Hold.class,manager.enforceEntryRules(candidate,"NVDA",null));
            }
            var exit = new TradingSignal.Sell("exit");
            assertSame(exit,manager.enforceEntryRules(exit,"SPY",regime));
        }
        var x = vector();
        manager.evaluateWithHistory("SPY",100,0,x,MarketRegime.WEAK_BEAR);
        manager.evaluateWithHistory("SH",100,0,x,MarketRegime.WEAK_BEAR);
        assertEquals(Set.of(StrategyGate.MACD_NONPOSITIVE),manager.entryGates());
    }

    @Test void rsiVetoRemainsVisibleWhenMeanReversionFollowsMacd() {
        var manager = new StrategyManager(null,null,new Config());
        var closes = IntStream.range(0,100).mapToObj(i -> 100.0 + i*.02 + .01*Math.pow(Math.max(0,i-88),3)).toList();
        manager.evaluateWithHistory("NVDA",closes.getLast(),0,closes,MarketRegime.RANGE_BOUND);
        assertTrue(manager.entryGates().containsAll(Set.of(StrategyGate.MACD_BUY,
                StrategyGate.MACD_RSI_HIGH,StrategyGate.MEAN_WAIT)),manager.entryGates().toString());
    }

    @Test void multiTimeframeTrendMeasuresTenChangesAcrossElevenCloses() {
        var at = java.time.Instant.parse("2026-12-30T18:00:00Z");
        var broker = new com.trading.backtest.HistoricalReplayBrokerClient(at);
        for (var frame : com.trading.analysis.MultiTimeframeAnalyzer.Timeframe.values()) {
            var bars = IntStream.range(0,100).mapToObj(i -> {
                double price = i < 80 ? 90 : i < 90 ? 97 : i < 99 ? 99 : 100;
                var time = at.minusSeconds((101L-i)*frame.getMinutes()*60L);
                return new com.trading.api.model.Bar(time,price,price,price,price,1000);
            }).toList();
            broker.loadBars("TEST",frame.getAlpacaFormat(),bars);
        }
        var analyzer = new com.trading.analysis.MultiTimeframeAnalyzer(broker,new Config());
        var cycle = new com.trading.analysis.DecisionCycle(at,com.trading.analysis.DecisionCycle.Phase.READY);
        var analysis = cycle.signal(() -> analyzer.analyze("TEST"));
        assertFalse(analysis.signals().isEmpty());
        for (var frame : analysis.signals())
            assertEquals(com.trading.analysis.MultiTimeframeAnalyzer.TrendDirection.STRONG_UP,frame.trend());
    }

    @Test void completeFiftyBarWindowIsSufficientForMacroTrendGuard() {
        var manager = new StrategyManager(null,null,new Config());
        assertTrue(manager.isShortTermDowntrend(Collections.nCopies(50,100.),99.));
        assertFalse(manager.isShortTermDowntrend(Collections.nCopies(50,100.),101.));
    }
}
