package com.trading.portfolio;
import java.time.*;
import java.util.*;
import static com.trading.portfolio.RotationCalibration.*;
import static com.trading.portfolio.CapitalRotation.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.trading.portfolio.CapitalRotation.Action.*;

class RotationContinuityTest {
    static final LocalDate DAY = LocalDate.parse("2026-12-24");
    static final ZoneId ET = ZoneId.of("America/New_York");
    static final Instant T=DAY.atTime(11,0).atZone(ET).toInstant();
    static final Duration STEP=Duration.ofMinutes(5);
    static final Safety OK = new Safety(true,true,true,true,true,true,true,true,true);
    static final Funds FULL = new Funds(2000,0,5000,0,.10,0);
    static final Funds CASH = new Funds(2000,600,5000,500,.10,1);
    static Signal signal(Feed feed,Instant time,boolean strong){
        return new Signal(feed,strong?"NEXT":"OLD",time,time.atZone(ET).toLocalDate().atTime(13,0).atZone(ET).toInstant(),strong?.02:-.02,strong?.01:-.01,.8);
    }
    static Fit fit(double oldBps, double nextBps) {
        var rows = new ArrayList<Label>();
        for (var d=DAY.minusDays(1); rows.size()<80; d=d.minusDays(1)) {
            if(d.getDayOfWeek().getValue()>5)continue;
            for(var feed:List.of(Feed.IEX,Feed.SIP))for(boolean strong:List.of(true,false)){
                var x=signal(feed,d.atTime(11,0).atZone(ET).toInstant(),strong);
                rows.add(new Label(x,30,x.through(30),strong?nextBps:oldBps));
            }
        }
        return new Fit(DAY,rows);
    }
    static Snapshot view(Fit fit,int step, Feed feed,Funds funds){
        var at=T.plus(STEP.multipliedBy(step));
        var frame=new Frame("sample",at,at,T.plusSeconds(3600),T.plusSeconds(6300),Duration.ofMinutes(30),OK,funds);
        var lot=new Lot(signal(feed,at,false),"lot",T.minusSeconds(5400),10,100,5,true);
        var alt=new Alternative(signal(feed,at,true),100,15,1,5,5,5,true);
        return fit.snapshot(frame,lot,List.of(alt)).orElseThrow();
    }
    private static List<Pair> pair(Fit fit,Funds cash) {
        return List.of(new Pair(view(fit,-1,Feed.IEX,cash),view(fit,0,Feed.IEX,cash)));
    }

    @Test void calibratedActionsAndFeedChange() {
        var good=fit(10,120);
        assertEquals(ADD_FROM_CASH,select(pair(good,CASH),STEP).action());
        assertEquals(EXIT_FOR_SWITCH,select(pair(good,FULL),STEP).action());
        assertEquals(HOLD,select(pair(fit(10,10),CASH),STEP).action());
        assertEquals(EXIT_ONLY,select(pair(fit(-50,10),FULL),STEP).action());
        for (var funds : List.of(CASH,FULL)) {
            var mixed = new Pair(view(good,-1,Feed.IEX,funds),view(good,0,Feed.SIP,funds));
            assertEquals(HOLD,select(List.of(mixed),STEP).action());
        }
    }

    @Test void switchedFeedMissingOriginOrStaleForecastCannotReplace() {
        var fit=fit(10,120);
        var p=pending(pair(fit,FULL),STEP).orElseThrow();
        var sold=new Sale("sample",p.exit().decisionId(),"lot","OLD",Phase.FILLED,10,0,T.plusSeconds(60),true);
        var fresh=view(fit,1,Feed.IEX,CASH);
        var plain=new Candidate("NEXT",100,15,1,new Forecast(80,0,5),5,5,true);
        for (var alternatives:List.of(view(fit,1,Feed.SIP,CASH).alternatives(),
                view(fit,0,Feed.IEX,CASH).alternatives(),List.of(plain))) {
            var stale = new Snapshot(fresh.frame(),null,alternatives);
            assertEquals(STAY_IN_CASH,p.afterSale(sold,stale).action());
        }
        var next=new Snapshot(fresh.frame(),null,fresh.alternatives());
        var partial=new Sale("sample",p.exit().decisionId(),"lot","OLD",Phase.PARTIAL,9,1,T.plusSeconds(60),true);
        assertEquals(WAIT_FOR_RECONCILIATION,p.afterSale(partial,next).action());
        var replay=pending(pair(fit(10,120),FULL),STEP).orElseThrow();
        assertEquals(p.exit(),replay.exit());
        assertEquals(WAIT_FOR_RECONCILIATION,replay.afterSale(partial,next).action());
        assertEquals(REPLACEMENT_FROM_REFRESHED_CASH,p.afterSale(sold,next).action());
        assertEquals(p.afterSale(sold,next),replay.afterSale(sold,next));
    }

    @Test void persistenceUsesObservedBarTimeEvenWithUnevenPolling() {
        var fit=fit(10,120);
        var now=view(fit,0,Feed.IEX,CASH);
        var f=now.frame();
        var delayed=new Frame(f.account(),T.plusSeconds(30),T,f.entryCutoff(),f.exitDeadline(),f.horizon(),OK,CASH);
        var latest=new Snapshot(delayed,now.holding(),now.alternatives());
        var pair=new Pair(view(fit,-1,Feed.IEX,CASH),latest);
        assertEquals(ADD_FROM_CASH,select(List.of(pair),STEP).action());
    }

    @Test void mixedPortfolioFeedsVetoEvenWhenEachPairIsIndividuallyConsistent() {
        var fit=fit(10,120);
        var first=pair(fit,CASH).get(0);
        for (var feed : List.of(Feed.IEX,Feed.SIP)) {
            var other=new ArrayList<Snapshot>();
            for (var step : List.of(-1,0)) {
                var frame=view(fit,step,feed,CASH).frame();
                var x=signal(feed,frame.observedAt(),false);
                var y=new Signal(feed,"HELD",x.at(),x.close(),x.momentum(),x.excess(),x.efficiency());
                other.add(fit.snapshot(frame,new Lot(y,"sibling",T.minusSeconds(5400),5,100,5,true),
                        List.of()).orElseThrow());
            }
            var second=new Pair(other.get(0),other.get(1));
            var expected=feed==Feed.IEX ? ADD_FROM_CASH : HOLD;
            assertEquals(expected,select(List.of(first,second),STEP).action());
            assertEquals(expected,select(List.of(second,first),STEP).action());
        }
    }

    @Test void repeatedPollOfSameCompletedBarKeepsTheDecisionIdentity() {
        var fit=fit(10,120);
        var old=pair(fit,FULL).get(0);
        var f=old.current().frame();
        var later=new Frame(f.account(),T.plusSeconds(10),T,f.entryCutoff(),f.exitDeadline(),f.horizon(),OK,FULL);
        var update=new Snapshot(later,old.current().holding(),old.current().alternatives());
        var first=pending(List.of(old),STEP).orElseThrow();
        var second=pending(List.of(new Pair(old.previous(),update)),STEP).orElseThrow();
        assertEquals(first.exit(),second.exit());
        var sip=pending(List.of(new Pair(view(fit,-1,Feed.SIP,FULL),view(fit,0,Feed.SIP,FULL))),STEP).orElseThrow();
        assertNotEquals(first.exit().decisionId(),sip.exit().decisionId());
    }
}
