package com.trading.portfolio;

import java.time.*;
import java.util.*;
import static com.trading.portfolio.RotationMarket.*;
import static com.trading.portfolio.CapitalRotation.*;
import static com.trading.portfolio.CapitalRotation.Action.*;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class RotationReplayIntegrationTest {
    static final LocalDate DAY=LocalDate.of(2026,12,24);
    static final Instant OPEN=DAY.atTime(9,30).atZone(ET).toInstant();
    static final Instant CLOSE=OPEN.plusSeconds(210*60);
    static final Safety OK=new Safety(true,true,true,true,true,true,true,true,true);
    static final Funds FULL=new Funds(2000,0,2000,0,.03,0), CASH=new Funds(2000,500,2000,500,.03,1);

    static Map<String,Map<Instant,Candle>> tape(LocalDate date) {
        var start=date.atTime(9,30).atZone(ET).toInstant();
        var data=new HashMap<String,Map<Instant,Candle>>();
        for (var name:List.of("OLD","NEXT","SPY","QQQ")) {
            int slope=name.equals("NEXT")?1:name.equals("OLD")?-1:0;
            var series=new ArrayList<Candle>();
            for (int i=0;i<42;i++) {
                double price=100+slope*i*.5;
                series.add(new Candle(start.plusSeconds(300L*i),price,price+1,price-1,price+slope*.5,20));
            }
            data.put(name,index(series,start.plusSeconds(210*60)));
        }
        return data;
    }
    static RotationCalibration.Fit fit(int count) {
        var data=tape(DAY);
        var days=new HashMap<LocalDate,Instant>();
        days.put(DAY,CLOSE);
        for (var date=DAY.minusDays(1);days.size()<=count;date=date.minusDays(1)) {
            if (date.getDayOfWeek().getValue()>5) continue;
            days.put(date,date.atTime(13,0).atZone(ET).toInstant());
            tape(date).forEach((s,series)->data.get(s).putAll(series));
        }
        return train(DAY,days,data);
    }
    static final RotationCalibration.Fit FIT=fit(20);
    static final Set<String> NAMES=Set.of("OLD","NEXT");
    static final Instant T=OPEN.plusSeconds(5400);
    static Book book(int t) {
        return build(T.plusSeconds(300L*t),CLOSE,tape(DAY),NAMES,FIT).orElseThrow();
    }
    static Frame frame(Book b,Funds funds) {
        return new Frame("demo",b.at().plusSeconds(15),b.at(),CLOSE.minusSeconds(3600),
                CLOSE.minusSeconds(900),Duration.ofMinutes(30),OK,funds);
    }
    static List<Holding> held(Book b) {
        return List.of(new Holding("OLD","lot",OPEN,10,90,b.forecast("OLD").orElseThrow(),true));
    }
    static List<Candidate> choices(Book b) {
        return List.of(new Candidate("NEXT",111,10,1,b.forecast("NEXT").orElseThrow(),COST,0,true));
    }
    static RotationDesk start() {
        var desk=new RotationDesk();
        var b=book(-1);
        assertTrue(desk.decide(frame(b,FULL),held(b),choices(b)).isEmpty());
        assertTrue(desk.decide(frame(b,FULL),held(b),choices(b)).isEmpty());
        b=book(0);
        var d=desk.decide(frame(b,FULL),held(b),choices(b)).orElseThrow();
        assertEquals(EXIT_FOR_SWITCH,d.proposal().action());
        desk.submitted(d,frame(b,FULL),held(b),"amend");
        return desk;
    }
    @Test void previousDatesOnlyCommonClockAndEarlyClose() {
        var b=book(0);
        assertEquals(List.of("NEXT","OLD"),b.ranked());
        assertTrue(b.current(T.plusSeconds(59),CLOSE));
        assertTrue(!b.current(T.plusSeconds(60),CLOSE));
        assertTrue(b.forecast("NEXT").orElseThrow().forwardBps()>0);
        assertTrue(b.forecast("OLD").orElseThrow().forwardBps()<0);
        assertTrue(build(T,CLOSE,tape(DAY),NAMES,fit(19)).orElseThrow().forecast("NEXT").isEmpty());
        var bad=tape(DAY);
        bad.get("SPY").remove(T.minusSeconds(300));
        assertTrue(build(T,CLOSE,bad,NAMES,FIT).isEmpty());
        assertTrue(build(CLOSE,CLOSE,tape(DAY),NAMES,FIT).isEmpty());
        var duplicate=tape(DAY).get("NEXT").get(T);
        assertThrows(IllegalArgumentException.class,()->index(List.of(duplicate,duplicate),CLOSE));
        assertTrue(index(List.of(duplicate),T).isEmpty());
    }
    @Test void exactAmendmentOnceOnly() {
        var d=start();
        var b=book(1);
        d.record("lot","amend","amend",T.plusSeconds(30),10);
        var p=d.decide(frame(b,CASH),List.of(),choices(b)).orElseThrow().proposal();
        assertEquals(REPLACEMENT_FROM_REFRESHED_CASH,p.action());
        assertTrue(p.shares()<=3 && p.shares()>0);
        d.record("lot","amend","amend",T.plusSeconds(30),10);
        assertTrue(d.decide(frame(b,CASH),List.of(),choices(b)).isEmpty());
        assertTrue(new RotationDesk().decide(frame(b,CASH),List.of(),choices(b)).isEmpty());
    }
    @Test void wrongLegPartialLateAndUnrefreshedCannotReplace() {
        var b=book(1);
        for (int i=0;i<6;i++) {
            var d=start();
            d.record(i==4?"other":"lot",i==3?"other":"amend",i==0?null:"amend",
                    T.plusSeconds(i==2?300:40),i==1?7:10);
            var result=d.decide(frame(b,i==5?FULL:CASH),List.of(),choices(b));
            assertTrue(result.isEmpty() || result.get().proposal().action()==STAY_IN_CASH);
        }
    }
    @Test void conflictingCompletionTimeAbandonsReplacementButIdenticalReplayIsHarmless() {
        var b=book(1);
        var conflicted=start();
        conflicted.record("lot","amend","amend",T.plusSeconds(30),10);
        conflicted.record("lot","amend","amend",T.plusSeconds(31),10);
        var unknown=conflicted.decide(frame(b,CASH),List.of(),choices(b));
        assertTrue(unknown.isEmpty() || unknown.get().proposal().action()==STAY_IN_CASH);

        var repeated=start();
        repeated.record("lot","amend","amend",T.plusSeconds(30),10);
        repeated.record("lot","amend","amend",T.plusSeconds(30),10);
        assertEquals(REPLACEMENT_FROM_REFRESHED_CASH,
                repeated.decide(frame(b,CASH),List.of(),choices(b)).orElseThrow().proposal().action());
    }

    @Test void addAndExitOnlyDoNotCreateReplacementTickets() {
        for (boolean add:List.of(true,false)) {
            var d=new RotationDesk();
            for(int i=-1;i<=0;i++) {
                var b=book(i);
                var r=d.decide(frame(b,add?CASH:FULL),held(b),add?choices(b):List.of());
                if (i==0) {
                    assertEquals(add?ADD_FROM_CASH:EXIT_ONLY,r.orElseThrow().proposal().action());
                    assertTrue(r.get().ticket()==null);
                }
            }
        }
    }
}
