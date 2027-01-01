package com.trading.backtest;

import com.trading.api.model.Bar;
import com.trading.strategy.*;
import com.trading.exits.AdaptiveExitEngine.Policy;
import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.strategy.SmallAccountEngine.Entry;
import com.trading.backtest.JointBooks.Period;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.trading.backtest.JointBooks.*;
import static com.trading.backtest.SessionSimulator.*;
import static org.junit.jupiter.api.Assertions.*;

class SmallAccountEngineTest {
    private static final LocalDate DATE=LocalDate.of(2025,3,10);
    private static final Instant OPEN=DATE.atTime(9,30).atZone(ET).toInstant();
    private static Instant at(int i) {return OPEN.plusSeconds(300L*i);}
    private static final Rules RULES=new Rules(3,.2475,.01,.014,.015,10,LocalTime.of(15,45));
    private static final Controls LIMITS=new Controls(.01,10,LocalTime.of(15,0),
            Duration.ofHours(2),Duration.ofMinutes(15));
    private static List<Bar> day() {
        var bars=new ArrayList<Bar>();
        for(int i=0;i<78;i++) bars.add(new Bar(at(i),100,100,100,100,1000));
        return bars;
    }
    private static Result simulate(List<Bar> bars,int... slots) {
        var tape=new TreeMap<Instant,List<Candidate>>();
        for(int i:slots) tape.put(at(i),List.of(new Candidate("X","test",1,at(i))));
        return replay(DATE,Map.of("X",bars),tape,500,RULES,Policy.FIXED,LIMITS);
    }
    @Test void affordabilityUsesBothTheKnownPriceAndOpeningFill() {
        var bars=day();
        bars.set(0,new Bar(OPEN,126,126,126,126,100));
        assertEquals(1,simulate(bars,1).rejected().get(Reject.CASH));
        assertEquals(1,simulate(bars,2).trades().getFirst().shares());
        bars.set(2,new Bar(at(2),125,125,125,125,100));
        assertTrue(simulate(bars,2).trades().isEmpty());
    }
    @Test void cooldownAndEntryCutoffCannotSuppressExistingExits() {
        var bars=day();
        bars.set(1,new Bar(at(1),100,100,98,100,100));
        var r=simulate(bars,1,2,25,26,66);
        assertEquals(2,r.trades().size());
        assertEquals(2,r.rejected().get(Reject.COOLDOWN));
        // The earlier lot is still held at 15:00 and takes precedence over entry timing.
        assertEquals(1,r.rejected().get(Reject.HELD));
        var late=simulate(day(),66);
        assertEquals(1,late.rejected().get(Reject.CUTOFF));
        assertTrue(late.trades().isEmpty());
        assertEquals(1,simulate(day(),65).trades().size());
        assertEquals(Exit.EOD,r.trades().getLast().reason());
        assertEquals(at(75),r.trades().getLast().exitBar());
    }
    @Test void doesNotInventMissingIntervalsOrAcceptDuplicateTimestamps() {
        var bars=day();
        bars.add(1,new Bar(OPEN.plusSeconds(60),100,102,99,101,10));
        var window=EtfMinutes.windows(OPEN,bars).getFirst();
        assertEquals(101,window.close());
        assertEquals(1010,window.volume());
        bars.add(1,bars.getFirst());
        assertTrue(EtfMinutes.windows(OPEN,bars).isEmpty());
        bars=day();
        bars.remove(41);
        assertTrue(EtfMinutes.windows(OPEN,bars).isEmpty());
    }
    @Test void costIsChargedOnBothLegsAndFractionalBracketsAreNotEligible() {
        var p=SmallAccountEngine.payoff(100,99,101,1,10).orElseThrow();
        assertEquals(1.0995,p.riskUsd(),1e-8);
        assertEquals(.8995,p.rewardUsd(),1e-8);
        assertEquals(1.0995/1.999,p.breakEvenWinRate(),1e-8);
        assertTrue(SmallAccountEngine.payoff(100,99,100.05,1,10).isEmpty());
        assertTrue(SmallAccountEngine.payoff(100,99,101,.9,10).isEmpty());
    }
    @Test void alternativeSignalsCannotBeMistakenForRoutedOrders() {
        var r=MarketRegime.WEAK_BEAR;
        var pick=new RankedUniverse.Pick("X",r,at(8),100,"RANGE",
                List.of(new IntradayEngine.Proposal("MEAN_REVERSION",.8,true,"test")),1e6,.002);
        var active=SmallAccountEngine.setups(pick,r,at(8),false,"",100,123,10);
        assertEquals(List.of(Entry.CONFIRMATION,Entry.RECOVERY),active.stream()
                .map(SmallAccountEngine.Setup::entry).toList());
        assertTrue(SmallAccountEngine.setups(pick,r,at(9),true,"A",100,123,10).isEmpty());
        assertTrue(SmallAccountEngine.setups(pick,r,at(8),true,"A",100,99,10).isEmpty());
    }
    @Test void selectionIgnoresLaterPerformanceAndRequiresBothAccountSizes() {
        var books=new JointBooks();
        var other=new Pair(Entry.RECOVERY,Policy.SHORT_TARGET);
        var grid=List.of(BASE,other);
        for (int c:CAPITALS) for (int b:COSTS) {
            var a=books.book(Period.FIT,c,b,BASE);
            a.trades=20;a.active=10;a.cash+=2;
            var candidate=books.book(Period.FIT,c,b,other);
            candidate.trades=20;candidate.active=10;candidate.cash+=5;
            books.book(Period.TEST,c,b,BASE).cash+=1000;
        }
        assertEquals(other,books.select(grid).orElseThrow());
        books.book(Period.FIT,500,20,other).active=9;
        assertEquals(BASE,books.select(grid).orElseThrow());
        assertFalse(books.passes(Period.TEST,other));
        assertArrayEquals(new double[]{0,0},interval(List.of(1.,-1.),List.of(1.,-1.)));
    }
}
