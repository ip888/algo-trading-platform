package com.trading.backtest;

import com.trading.exits.AdaptiveExitEngine;
import com.trading.exits.AdaptiveExitEngine.Policy;
import com.trading.api.model.Bar;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

import static com.trading.backtest.SessionSimulator.*;
import static org.junit.jupiter.api.Assertions.*;

class SessionSimulatorTest {
    private static final LocalDate DATE = LocalDate.of(2026,3,9); // first session after DST
    private static final Instant OPEN = Instant.parse("2026-03-09T13:30:00Z");
    private static final Rules RULES = new Rules(2,.6,.01,.014,.015,10,LocalTime.of(15,45));

    private static Instant at(int i) { return OPEN.plusSeconds(i*300L); }
    private static Candidate buy(String symbol, int i, double score) {
        return new Candidate(symbol,"test",score,at(i));
    }
    private static List<Bar> day(double price) {
        var bars = new ArrayList<Bar>();
        for (int i=0; i<78; i++) bars.add(new Bar(at(i),price,price,price,price,100));
        return bars;
    }

    @Test void ranksBeforeSizingAndReservesCostsAndCash() {
        var tape = Map.of("B",day(100),"A",day(100),"C",day(100),"D",day(999));
        var entries = List.of(buy("C",1,.2),buy("B",1,.7),buy("A",1,.7),
                buy("A",1,.6),buy("D",1,1),buy("A",0,.8));
        var result = replay(DATE,tape,Map.of(at(1),entries),1000,RULES);
        assertEquals(result,replay(DATE,tape,Map.of(at(1),entries.reversed()),1000,RULES));
        assertEquals(Map.of(Reject.STALE,1,Reject.CASH,1,Reject.HELD,1,Reject.FULL,1),result.rejected());
        assertEquals(List.of(5,4),result.trades().stream().map(Trade::shares).toList());
        assertEquals("A",result.trades().getFirst().signal().symbol());
        assertEquals(999.1,result.cash(),1e-8);
        assertEquals(.5,result.trades().getFirst().costs(),1e-8);
    }

    @Test void nextOpenAndAmbiguousEntryBarUseStop() {
        var bars = day(90);
        bars.set(1,new Bar(at(1),100,102,98,100,100));
        var trade = replay(DATE,Map.of("A",bars),Map.of(at(1),List.of(buy("A",1,1))),
                1000,RULES).trades().getFirst();
        assertEquals(100,trade.entry());
        assertEquals(99,trade.exit());
        assertEquals(Exit.STOP,trade.reason());
        assertEquals(at(1),trade.exitBar());
    }

    @Test void gapStopAndProfitLimit() {
        var a = day(100);
        a.set(2,new Bar(at(2),96,105,95,100,100));
        var b = day(100);
        b.set(2,new Bar(at(2),102,103,95,100,100));
        var result = replay(DATE,Map.of("A",a,"B",b),Map.of(at(1),List.of(buy("A",1,1),
                buy("B",1,.9))),1000,RULES);
        assertEquals(96,result.trades().getFirst().exit());
        assertEquals(101.4,result.trades().getLast().exit(),1e-8);
        assertEquals(Exit.TARGET,result.trades().getLast().reason());
        assertEquals(result.cash()-1000,result.trades().stream().mapToDouble(Trade::net).sum(),1e-8);
    }

    @Test void markToMarketHaltLiquidatesNextOpenAndLocksRemainder() {
        var bars = day(100);
        bars.set(1,new Bar(at(1),100,100,99.1,99.1,100));
        bars.set(2,new Bar(at(2),98,100,98,100,100));
        var rules = new Rules(1,1,.01,.014,.005,0,LocalTime.of(15,45));
        var result = replay(DATE,Map.of("A",bars),Map.of(at(1),List.of(buy("A",1,1)),
                at(3),List.of(buy("A",3,1))),1000,rules);
        assertTrue(result.halted());
        assertEquals(991,result.equity().get(1),1e-8);
        assertEquals(Exit.DAILY_LOSS,result.trades().getFirst().reason());
        assertEquals(1,result.trades().size());
        assertEquals(980,result.cash(),1e-8);
    }

    @Test void flattenUsesScheduledOpenAndIgnoresLaterBars() {
        var bars = day(100);
        bars.set(75,new Bar(at(75),100.5,110,90,110,100));
        var result = replay(DATE,Map.of("A",bars,"B",day(100)),Map.of(at(74),List.of(buy("A",74,1)),
                at(75),List.of(buy("B",75,1))),1000,RULES);
        assertEquals(1,result.trades().size());
        var trade = result.trades().getFirst();
        assertEquals(Exit.EOD,trade.reason());
        assertEquals(100.5,trade.exit());
        assertEquals(at(75),trade.exitBar());
    }

    @Test void rejectsMissingStaleAndMalformedBars() {
        var bars = day(100);
        bars.set(2,bars.get(1));
        assertThrows(IllegalArgumentException.class,() -> replay(DATE,Map.of("A",bars),Map.of(),1000,RULES));
        bars.set(2,new Bar(at(2),100,99,95,96,100));
        assertThrows(IllegalArgumentException.class,() -> replay(DATE,Map.of("A",bars),Map.of(),1000,RULES));
        bars.remove(2);
        assertThrows(IllegalArgumentException.class,() -> replay(DATE,Map.of("A",bars),Map.of(),1000,RULES));
    }

    @Test void timeDecisionUsesNextOpenAndDoesNotAssumeFillAtSignalClose() {
        var bars = day(100);
        bars.set(13,new Bar(at(13),98,102,97,100,100));
        var t = replay(DATE,Map.of("X",bars),Map.of(at(1),List.of(buy("X",1,.9))),
                1000,RULES,Policy.FLAT_HOUR).trades().getFirst();
        assertEquals(at(13),t.exitBar());
        assertEquals(98,t.exit());
        assertEquals(Exit.TIME,t.reason());
    }

    @Test void trailingOnlyAppliesAfterCloseAndDoesNotSeeFutureRange() {
        var bars = day(100);
        bars.set(1,new Bar(at(1),100,100.65,99.8,100.6,100));
        bars.set(2,new Bar(at(2),100.5,101,99,100,100));
        var result = replay(DATE,Map.of("X",bars),Map.of(at(1),List.of(buy("X",1,.9))),
                1000,RULES,Policy.ADAPTIVE);
        var t = result.trades().getFirst();
        assertEquals(at(2),t.exitBar());
        assertEquals(100.45,t.exit(),.00001);
        assertEquals(Exit.STOP,t.reason());
    }

    @Test void neverWidenOrRaiseAboveCurrentMark() {
        assertEquals(100,AdaptiveExitEngine.bearishFloor(99,100,100.03));
        assertEquals(100.1,AdaptiveExitEngine.bearishFloor(99,100,100.2),.00001);
        assertEquals(100.3,AdaptiveExitEngine.bearishFloor(100.3,100,101));
        var p = AdaptiveExitEngine.open(Policy.ADAPTIVE,100,.003,.005,.006);
        assertEquals(99.7,p.stop(),.00001);
        assertEquals(100.5,p.target(),.00001);
        assertThrows(IllegalArgumentException.class,()->p.afterClose(101,5));
    }

    @Test void sampledExcursionsCannotLeakAcrossPartialFillsOrReentries() {
        var a = AdaptiveExitEngine.Excursion.observe(null,OPEN,100,2,101);
        var b = AdaptiveExitEngine.Excursion.observe(a,OPEN,100,2,99);
        assertEquals(100,b.peakBps(),1e-8);
        assertEquals(-100,b.troughBps(),1e-8);
        assertEquals(0,AdaptiveExitEngine.Excursion.observe(b,OPEN,100,1,99).peakBps());
        assertEquals(0,AdaptiveExitEngine.Excursion.observe(b,at(1),100,2,99).peakBps());
        assertNull(AdaptiveExitEngine.Excursion.observe(b,OPEN,100,2,Double.NaN));
    }

    @Test void protectedStopDefersFlatHourAndDelayedBreakEvenAltersOnlyFutureBars() {
        var p = AdaptiveExitEngine.open(Policy.PROTECTED20,100,.01,.014,.003);
        assertFalse(p.afterClose(100,60).closeNextOpen());
        assertTrue(p.afterClose(99.9,240).closeNextOpen());
        assertEquals(100,p.afterClose(100.3,15).stop());
        var d = AdaptiveExitEngine.open(Policy.DELAYED20,100,.01,.014,.003);
        assertTrue(d.afterClose(100.3,15).stop()<100);
        assertEquals(100,d.afterClose(100.6,20).stop());
    }
}
