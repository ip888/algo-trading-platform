package com.trading.portfolio;

import com.trading.portfolio.RotationCalibration.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RotationCalibrationTest {
    private static final LocalDate DAY = LocalDate.parse("2026-12-24");
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private Signal signal(LocalDate day, Feed feed, String symbol, int hour) {
        return new Signal(feed, symbol, day.atTime(hour,15).atZone(ET).toInstant(),
                day.atTime(13,0).atZone(ET).toInstant(), .02,.01,.75);
    }
    private Label label(Signal s, double bps) {
        return new Label(s,30,s.through(30),bps);
    }
    private List<Label> prior(int n) {
        var rows = new ArrayList<Label>();
        for (var d=DAY.minusDays(1); rows.size()<n; d=d.minusDays(1))
            if (d.getDayOfWeek().getValue()<=5) rows.add(label(signal(d,Feed.IEX,"AAA",10),40));
        return rows;
    }
    @Test void previousDaysOnlyWithOneGrossForecastAndNoFutureLeakage() {
        var query = signal(DAY,Feed.IEX,"BBB",10);
        var rows = prior(20);
        var before = new Fit(DAY,rows).estimate(query,30,5).orElseThrow();
        assertEquals(20,before.sessions());
        assertEquals(20.0,before.forecast().forwardBps());
        assertEquals(5.0,before.forecast().exitCostBps());
        assertTrue(before.trainedThrough().isBefore(DAY));
        rows.add(label(query,-500));
        rows.add(new Label(signal(DAY.minusDays(1),Feed.IEX,"LATE",10),30,query.at(),-500));
        assertEquals(before,new Fit(DAY,rows).estimate(query,30,5).orElseThrow());
    }
    @Test void repetitionsAndMoreSymbolsDoNotIncreaseDayCount() {
        var rows = prior(19);
        var query = signal(DAY,Feed.IEX,"BBB",10);
        rows.addAll(new ArrayList<>(rows));
        rows.add(label(signal(DAY.minusDays(1),Feed.IEX,"XYZ",10),-40));
        assertTrue(new Fit(DAY,rows).estimate(query,30,5).isEmpty());
        rows.add(prior(20).get(19));
        var estimate = new Fit(DAY,rows).estimate(query,30,5).orElseThrow();
        assertEquals(19.0,estimate.forecast().forwardBps(),1e-9);
        assertTrue(estimate.forecast().uncertaintyBps()>0);
    }
    @Test void rejectsEarlyLabelConflictingRevisionAndCrossSessionWindow() {
        var query = signal(DAY,Feed.IEX,"BBB",10);
        assertThrows(IllegalArgumentException.class,()->new Label(query,30,query.through(30).minusSeconds(1),1));
        var rows=prior(20);
        rows.add(label(rows.get(0).signal(),41));
        assertThrows(IllegalArgumentException.class,()->new Fit(DAY,rows));
        var late=signal(DAY,Feed.IEX,"BBB",12);
        assertThrows(IllegalArgumentException.class,()->new Label(late,60,late.through(60),100));
    }
    @Test void cannotPoolDifferentFeedHorizonWindowOrDay() {
        var fit=new Fit(DAY,prior(30));
        assertTrue(fit.estimate(signal(DAY,Feed.DEVELOPMENT,"BBB",10),30,5).isEmpty());
        assertTrue(fit.estimate(signal(DAY,Feed.SIP,"BBB",10),30,5).isEmpty());
        assertTrue(fit.estimate(signal(DAY,Feed.IEX,"BBB",10),15,5).isEmpty());
        assertTrue(fit.estimate(signal(DAY,Feed.IEX,"BBB",12),30,5).isEmpty());
        assertTrue(fit.estimate(signal(DAY.minusDays(1),Feed.IEX,"BBB",10),30,5).isEmpty());
    }

    private Optional<CapitalRotation.Snapshot> sample(Fit fit, int minute, Feed feed, int horizon, boolean risk) {
        var base = signal(DAY, Feed.IEX, "OLD", 10);
        var at = base.at().plusSeconds(minute * 60L);
        var old = new Signal(Feed.IEX,"OLD",at,base.close(),.01,.005,.9);
        var next = new Signal(feed,"NEXT",at,base.close(),.02,.01,.8);
        var safe = new CapitalRotation.Safety(true,true,true,true,true,true,true,true,true);
        var funds = new CapitalRotation.Funds(2000,600,5000,500,.1,1);
        var frame = new CapitalRotation.Frame("demo",at,at,base.close().minusSeconds(3600),
                base.close().minusSeconds(900),Duration.ofMinutes(horizon),safe,funds);
        return fit.snapshot(frame,new Lot(old,"lot",base.at().minusSeconds(4500),10,100,5,true),
                List.of(new Alternative(next,100,15,1,5,5,5,risk)));
    }

    @Test void calibratedPairUsesRealSelectorAndKeepsPortfolioVetoes() {
        var fit = new Fit(DAY,prior(20));
        var prev = sample(fit,0,Feed.IEX,30,true).orElseThrow();
        for (boolean approved : List.of(true,false)) {
            var now = sample(fit,5,Feed.IEX,30,approved).orElseThrow();
            var pick = CapitalRotation.select(List.of(new CapitalRotation.Pair(prev,now)),Duration.ofMinutes(5));
            assertEquals(approved ? CapitalRotation.Action.ADD_FROM_CASH : CapitalRotation.Action.HOLD,pick.action());
            assertEquals(approved ? 2 : 0,pick.shares());
        }
        assertTrue(sample(fit,0,Feed.SIP,30,true).isEmpty());
        assertTrue(sample(fit,0,Feed.IEX,25,true).isEmpty());
        assertTrue(sample(new Fit(DAY,prior(19)),0,Feed.IEX,30,true).isEmpty());
    }
}
