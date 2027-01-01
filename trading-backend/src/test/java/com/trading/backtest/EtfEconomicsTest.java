package com.trading.backtest;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import com.trading.exits.AdaptiveExitEngine.Policy;
import com.trading.strategy.IntradayEngine.Proposal;
import com.trading.strategy.RankedUniverse.Pick;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.trading.analysis.MarketRegimeDetector.MarketRegime.*;
import static com.trading.backtest.SessionSimulator.*;
import static com.trading.strategy.EtfEconomics.*;
import static org.junit.jupiter.api.Assertions.*;

class EtfEconomicsTest {
    private static final LocalDate DATE=LocalDate.of(2026,1,5);
    private static final Instant OPEN=DATE.atTime(9,30).atZone(ET).toInstant();
    private static Pick pick(MarketRegime mode,String market,double range,String... sources) {
        var proposals=Arrays.stream(sources).map(s->new Proposal(s,.8,true,"example")).toList();
        return new Pick("XLE",mode,OPEN.plusSeconds(2400),100,market,proposals,1e6,range);
    }

    @Test void weakBearRequiresImpulseAndRisingBenchmarkEvenWhenRecoveryPassedOldCheck() {
        var bounce=pick(WEAK_BEAR,"UP",.002,"MEAN_REVERSION");
        assertTrue(bounce.qualityConfirmed());
        assertFalse(assess(bounce).bearConfirmed());
        for (var confirm:List.of("TREND","ORB")) {
            assertFalse(assess(pick(WEAK_BEAR,"UP",.002,confirm)).bearConfirmed());
            assertFalse(assess(pick(WEAK_BEAR,"RANGE",.002,"MOMENTUM",confirm)).bearConfirmed());
            assertTrue(assess(pick(WEAK_BEAR,"UP",.002,"MOMENTUM",confirm)).bearConfirmed());
        }
        assertTrue(assess(pick(RANGE_BOUND,"RANGE",.002,"MEAN_REVERSION")).bearConfirmed());
    }

    @Test void bandBoundariesAndDistinctBrackets() {
        var quiet=assess(pick(WEAK_BULL,"UP",.00149,"MEAN_REVERSION"));
        var normal=assess(pick(WEAK_BULL,"UP",.0015,"MEAN_REVERSION"));
        var fast=assess(pick(WEAK_BULL,"UP",.004,"MEAN_REVERSION"));
        assertEquals(Band.QUIET,quiet.band());
        assertEquals(Policy.PROTECTED_SHORT,quiet.exit());
        assertFalse(quiet.bandConfirmed());
        assertEquals(Band.NORMAL,normal.band());
        assertEquals(Policy.PROTECTED20,normal.exit());
        assertTrue(normal.bandConfirmed());
        assertEquals(Band.FAST,fast.band());
        assertEquals(Policy.DELAYED20,fast.exit());
        assertFalse(fast.bandConfirmed());
        assertTrue(assess(pick(WEAK_BULL,"UP",.004,"ORB","MOMENTUM")).bandConfirmed());
        assertThrows(IllegalArgumentException.class,()->assess(pick(WEAK_BULL,"UP",Double.NaN,"ORB")));
    }

    @Test void strictBreakEvenUsesProceedsOnSale() {
        for (double bps:new double[]{0,10,20}) {
            double floor=minimumGrossBps(bps);
            assertEquals(1+bps/20000,(1+floor/10000)*(1-bps/20000),1e-12);
            assertFalse(clearsCosts(floor,bps));
            assertTrue(clearsCosts(floor+.0001,bps));
            assertFalse(clearsCosts(Double.POSITIVE_INFINITY,bps));
        }
        assertThrows(IllegalArgumentException.class,()->minimumGrossBps(-1));
        assertThrows(IllegalArgumentException.class,()->minimumGrossBps(Double.NaN));
    }

    @Test void sparseHistoryCannotJustifyAnEntry() {
        var h=new EtfEconomicsStudyTest.History();
        for (int i=0;i<20;i++) h.add(DATE,15);
        assertFalse(h.clears(10));
        for (int i=1;i<10;i++) h.add(DATE.plusDays(i),15);
        assertTrue(h.clears(10));
        assertFalse(h.clears(20));
    }

    @Test void twoSimultaneousOrdersKeepTheirOwnExitAndEodProtection() {
        var day=new ArrayList<Bar>();
        for (int i=0;i<78;i++)
            day.add(new Bar(OPEN.plusSeconds(i*300L),100,i==51?101.1:100,100,100,100));
        var cut=day.get(50).timestamp();
        var signals=List.of(new Candidate("XLE","test",1,cut),new Candidate("XLF","test",1,cut));
        var rules=new Rules(3,.25,.01,.014,.015,10,LocalTime.of(15,45));
        var r=replayWithExits(DATE,Map.of("XLE",day,"XLF",day),Map.of(cut,signals),500,rules,
                c->c.symbol().equals("XLE") ? Policy.PROTECTED_SHORT : Policy.PROTECTED20,null);
        assertEquals(2,r.trades().size());
        assertEquals("XLE",r.trades().getFirst().signal().symbol());
        assertEquals(Exit.TARGET,r.trades().getFirst().reason());
        assertEquals(Exit.EOD,r.trades().getLast().reason());
        assertEquals(500+r.trades().stream().mapToDouble(Trade::net).sum(),r.cash(),1e-9);
    }
}
