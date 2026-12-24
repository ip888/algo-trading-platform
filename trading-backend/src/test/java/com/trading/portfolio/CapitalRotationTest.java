package com.trading.portfolio;

import com.trading.portfolio.CapitalRotation.*;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import static com.trading.portfolio.CapitalRotation.*;
import static com.trading.portfolio.CapitalRotation.Action.*;
import static org.junit.jupiter.api.Assertions.*;

class CapitalRotationTest {
    private static final Instant T = Instant.parse("2026-12-24T16:00:00Z");
    private static final Duration STEP = Duration.ofMinutes(5);
    private static final Safety OK = new Safety(true,true,true,true,true,true,true,true,true);
    private static final Funds FULL = new Funds(2000,0,5000,0,.10,0);
    private static final Funds CASH = new Funds(2000,600,5000,500,.10,1);
    private static final Candidate NEXT = candidate("NEXT",60);

    private static Candidate candidate(String s, double bps) {
        return new Candidate(s,100,15,1,new Forecast(bps,5,5),5,5,true);
    }
    private static Frame frame(int minute, Funds funds, Safety safety) {
        Instant now = T.plusSeconds(minute*60L);
        return new Frame("test",now,now,T.plusSeconds(3600),T.plusSeconds(6300),
                Duration.ofMinutes(30),safety,funds);
    }
    private static Pair pair(String held, double bps, boolean canExit, Funds funds, Candidate... alternatives) {
        Holding lot = new Holding(held,"lot-"+held,T.minusSeconds(5400),10,100,
                new Forecast(bps,5,5),canExit);
        return new Pair(new Snapshot(frame(-5,funds,OK),lot,List.of(alternatives)),
                        new Snapshot(frame(0,funds,OK),lot,List.of(alternatives)));
    }
    private static Pending pendingSwitch() {
        return pending(List.of(pair("OLD",10,true,FULL,NEXT)),STEP).orElseThrow();
    }
    private static Sale sale(Pending p, Phase phase, int filled, int left) {
        return new Sale("test",p.exit().decisionId(),"lot-OLD","OLD",phase,filled,left,T.plusSeconds(60),true);
    }
    private static Snapshot after(Funds funds, Candidate... names) {
        return new Snapshot(frame(5,funds,OK),null,List.of(names));
    }

    @Test void usesFreeCashFirstAndRespectsReservePowerCostsAndWholeShares() {
        var pair = pair("OLD",-20,true,CASH,NEXT);
        var p = select(List.of(pair),STEP);
        assertEquals(ADD_FROM_CASH,p.action());
        assertEquals(2,p.shares());
        assertEquals("NEXT",p.symbol());
        assertTrue(pending(List.of(pair),STEP).isEmpty());
    }
    @Test void accountsForUncertaintyFrictionAndHoldingAtCurrentMark() {
        assertEquals(HOLD,select(List.of(pair("OLD",35,true,FULL,NEXT)),STEP).action());
        assertEquals(HOLD,select(List.of(pair("OLD",0,true,CASH,candidate("X",19))),STEP).action());
        assertEquals(EXIT_ONLY,select(List.of(pair("OLD",-25,true,FULL)),STEP).action());
        assertEquals(HOLD,select(List.of(pair("OLD",-25,false,FULL,NEXT)),STEP).action());
    }
    @Test void singleWinnerForCompetingLotsIsStableAcrossOrderAndRetries() {
        var a = pair("A",10,true,CASH,NEXT);
        var b = pair("B",-10,true,CASH,NEXT);
        var winner = select(List.of(a,b),STEP);
        assertEquals(ADD_FROM_CASH,winner.action());
        assertEquals(winner,select(List.of(b,a),STEP));
        assertEquals(HOLD,select(List.of(a,a),STEP).action());
        assertEquals(HOLD,select(List.of(a,pair("NEXT",10,true,CASH,NEXT)),STEP).action());
    }
    @Test void requireTwoCompletedIntervalsAndSameWinner() {
        var a=pair("OLD",0,true,CASH,NEXT);
        var b=pair("OLD",0,true,CASH,candidate("OTHER",60));
        assertEquals(HOLD,select(List.of(new Pair(a.previous(),b.current())),STEP).action());
        assertEquals(HOLD,select(List.of(new Pair(a.current(),a.current())),STEP).action());
        assertEquals(HOLD,select(List.of(a),Duration.ofMinutes(1)).action());
    }
    @Test void everySafetyVetoWinsEvenOverHighScore() {
        var a=pair("OLD",0,true,CASH,NEXT);
        for (int i=0;i<9;i++) {
            var safety=new Safety(i!=0,i!=1,i!=2,i!=3,i!=4,i!=5,i!=6,i!=7,i!=8);
            var bad=new Snapshot(frame(0,CASH,safety),a.current().holding(),List.of(NEXT));
            assertEquals(HOLD,select(List.of(new Pair(a.previous(),bad)),STEP).action());
        }
    }
    @Test void badDataOrMixedAccountsNeverCreateAProposal() {
        assertEquals(HOLD,select(List.of(pair("OLD",0,true,CASH,candidate("X",Double.NaN))),STEP).action());
        var a=pair("OLD",0,true,CASH,NEXT);
        for (var f : List.of(
                new Frame("other",T,T,T.plusSeconds(3600),T.plusSeconds(6300),Duration.ofMinutes(30),OK,CASH),
                new Frame("test",T,T.minusSeconds(61),T.plusSeconds(3600),T.plusSeconds(6300),Duration.ofMinutes(30),OK,CASH),
                new Frame("test",T,T.plusSeconds(1),T.plusSeconds(3600),T.plusSeconds(6300),Duration.ofMinutes(30),OK,CASH),
                new Frame("test",T,T,T,T.plusSeconds(6300),Duration.ofMinutes(30),OK,CASH),
                new Frame("test",T,T,T.plusSeconds(60),T.plusSeconds(1800),Duration.ofMinutes(30),OK,CASH))) {
            var b = new Snapshot(f,a.current().holding(),List.of(NEXT));
            assertEquals(HOLD,select(List.of(new Pair(a.previous(),b)),STEP).action());
        }
    }
    @Test void noSyntheticProceedsOrFollowupOnUnknownPartialOrCrossedIdentity() {
        var p=pendingSwitch();
        assertEquals(EXIT_FOR_SWITCH,p.exit().action());
        assertEquals("OLD",p.exit().symbol());
        for (var phase: Phase.values()) {
            if (phase == Phase.FILLED) continue;
            assertEquals(WAIT_FOR_RECONCILIATION,p.afterSale(sale(p,phase,10,0),after(CASH,NEXT)).action());
        }
        for (var invalid: List.of(sale(p,Phase.FILLED,9,0),sale(p,Phase.FILLED,10,1),
                new Sale("test","wrong","lot-OLD","OLD",Phase.FILLED,10,0,T,true),
                new Sale("test",p.exit().decisionId(),"lot-OLD","OLD",Phase.FILLED,10,0,T,false))) {
            assertEquals(WAIT_FOR_RECONCILIATION,p.afterSale(invalid,after(CASH,NEXT)).action());
        }
    }
    @Test void expiredChangedOrUnfundedReplacementStaysInCash() {
        var p=pendingSwitch();
        var sold=sale(p,Phase.FILLED,10,0);
        for (var s: List.of(after(FULL,NEXT),after(CASH,candidate("OTHER",90)),
                after(CASH,candidate("NEXT",15)),new Snapshot(frame(10,CASH,OK),null,List.of(NEXT)),
                new Snapshot(frame(0,CASH,OK),null,List.of(NEXT)))) {
            assertEquals(STAY_IN_CASH,p.afterSale(sold,s).action());
        }
    }
    @Test void onlyFreshFundsAndFrozenTargetAfterMatchedFill() {
        var p=pendingSwitch();
        var sold=sale(p,Phase.FILLED,10,0);
        var buy=p.afterSale(sold,after(CASH,NEXT));
        assertEquals(REPLACEMENT_FROM_REFRESHED_CASH,buy.action());
        assertEquals(2,buy.shares());
        assertEquals(buy,p.afterSale(sold,after(CASH,NEXT)));
        var wealthy = new Funds(2000,2000,2000,2000,0,1);
        assertEquals(9,p.afterSale(sold,after(wealthy,NEXT)).shares());
    }

    @Test void priceGapCannotEnlargeReplacementNotional() {
        var p=pendingSwitch();
        var sold=sale(p,Phase.FILLED,10,0);
        var wealthy=new Funds(4000,4000,4000,4000,0,1);
        var gap=new Candidate("NEXT",200,15,1,NEXT.outlook(),5,5,true);
        assertEquals(4,p.afterSale(sold,after(wealthy,gap)).shares());
    }
    @Test void noncanonicalSymbolOrSubsecondRepeatCannotCreateExposure() {
        var pair=pair("OLD",0,true,CASH,candidate("old",60));
        assertEquals(HOLD,select(List.of(pair),STEP).action());
        assertEquals(HOLD,select(List.of(pair("OLD",0,true,CASH,NEXT)),Duration.ofMillis(1)).action());
    }

    @Test void saleCannotBeReplayedForAnotherTargetOrAnOffCadenceObservation() {
        var original = pendingSwitch();
        var other = pending(List.of(pair("OLD",10,true,FULL,candidate("OTHER",60))),STEP).orElseThrow();
        assertNotEquals(original.exit().decisionId(),other.exit().decisionId());
        var sold = sale(original,Phase.FILLED,10,0);
        assertEquals(WAIT_FOR_RECONCILIATION,other.afterSale(sold,after(CASH,candidate("OTHER",60))).action());
        var f=frame(5,CASH,OK);
        var off=new Frame(f.account(),f.asOf(),f.observedAt().minusSeconds(20),f.entryCutoff(),
                f.exitDeadline(),f.horizon(),OK,CASH);
        assertEquals(STAY_IN_CASH,original.afterSale(sold,new Snapshot(off,null,List.of(NEXT))).action());
        var prior=pair("OLD",10,true,CASH,NEXT).current();
        assertEquals(HOLD,select(List.of(new Pair(prior,new Snapshot(off,prior.holding(),List.of(NEXT)))),STEP).action());
    }

    @Test void ownedLeaderCannotHideTheEligibleRunnerUpOrSetItsSwitchLimit() {
        var owned = candidate("HELD",120);
        var target = new Candidate("NEXT",100,2,1,NEXT.outlook(),5,5,true);
        var a = pair("OLD",0,true,CASH,owned,target);
        var b = pair("HELD",0,true,CASH);
        var add = select(List.of(a,b),STEP);
        assertEquals(ADD_FROM_CASH,add.action());
        assertEquals("NEXT",add.symbol());
        assertEquals(add,select(List.of(b,a),STEP));

        var x = pair("OLD",0,true,FULL,owned,target);
        var y = pair("HELD",0,true,FULL);
        var p = pending(List.of(x,y),STEP).orElseThrow();
        var replay = pending(List.of(y,x),STEP).orElseThrow();
        assertEquals("NEXT",p.exit().alternative());
        assertEquals(p.exit(),replay.exit());
        var funds = new Funds(2000,2000,2000,2000,0,1);
        var result = replay.afterSale(sale(p,Phase.FILLED,10,0),after(funds,owned,NEXT));
        assertEquals(REPLACEMENT_FROM_REFRESHED_CASH,result.action());
        assertEquals("NEXT",result.symbol());
        assertEquals(2,result.shares());
    }

    @Test void contradictoryCandidateCannotBypassAnotherLotVeto() {
        for (Funds f : List.of(CASH,FULL)) {
            var allow = pair("OLD",0,true,f,NEXT);
            var deny = pair("HELD",0,true,f,new Candidate("NEXT",100,15,1,NEXT.outlook(),5,5,false));
            var equal = pair("HELD",0,true,f,NEXT);
            for (var other : List.of(deny,new Pair(deny.previous(),equal.current()),
                    new Pair(equal.previous(),deny.current()))) {
                assertEquals(HOLD,select(List.of(allow,other),STEP).action());
                assertEquals(HOLD,select(List.of(other,allow),STEP).action());
                assertTrue(pending(List.of(allow,other),STEP).isEmpty());
            }
        }
    }

    @Test void changedSizingApprovalCannotReuseEarlierSaleConfirmation() {
        var capped = new Candidate("NEXT",100,2,1,NEXT.outlook(),5,5,true);
        var p = pending(List.of(pair("OLD",0,true,FULL,capped)),STEP).orElseThrow();
        var sold = sale(p,Phase.FILLED,10,0);
        for (var revised : List.of(NEXT,new Candidate("NEXT",101,2,1,NEXT.outlook(),5,5,true),
                new Candidate("NEXT",100,2,1,NEXT.outlook(),6,5,true))) {
            var replay = pending(List.of(pair("OLD",0,true,FULL,revised)),STEP).orElseThrow();
            assertNotEquals(p.exit().decisionId(),replay.exit().decisionId());
            assertEquals(WAIT_FOR_RECONCILIATION,replay.afterSale(sold,after(CASH,NEXT)).action());
        }
    }

    @Test void reconstructedSwitchCannotChangeWhichCompetitorsAreIgnored() {
        var a = pair("OLD",0,true,FULL,NEXT);
        var b = pair("HELD",0,true,FULL);
        var original = pending(List.of(a),STEP).orElseThrow();
        var expanded = pending(List.of(a,b),STEP).orElseThrow();
        var reordered = pending(List.of(b,a),STEP).orElseThrow();
        var refresh = after(CASH,NEXT,candidate("HELD",150));
        var sold = sale(original,Phase.FILLED,10,0);
        var otherSale = sale(expanded,Phase.FILLED,10,0);
        assertEquals(STAY_IN_CASH,original.afterSale(sold,refresh).action());
        assertEquals(WAIT_FOR_RECONCILIATION,expanded.afterSale(sold,refresh).action());
        assertEquals(WAIT_FOR_RECONCILIATION,original.afterSale(otherSale,refresh).action());
        assertNotEquals(original.exit().decisionId(),expanded.exit().decisionId());
        assertEquals(expanded.exit(),reordered.exit());
        assertEquals(REPLACEMENT_FROM_REFRESHED_CASH,reordered.afterSale(otherSale,refresh).action());
    }

    @Test void changedReplacementTermsKeepOneDecisionButDistinguishThePlan() {
        var p = pendingSwitch();
        var sold = sale(p,Phase.FILLED,10,0);
        var first = p.afterSale(sold,after(CASH,NEXT));
        var replay = pendingSwitch();
        assertEquals(first,replay.afterSale(sold,after(CASH,NEXT)));
        for (var revised : List.of(new Candidate("NEXT",99,15,1,NEXT.outlook(),5,5,true),
                new Candidate("NEXT",100,15,1,NEXT.outlook(),6,5,true),
                new Candidate("NEXT",100,14,1,NEXT.outlook(),5,5,true),
                new Candidate("NEXT",100,15,2,NEXT.outlook(),5,5,true),
                new Candidate("NEXT",100,1,1,NEXT.outlook(),5,5,true))) {
            var changed = replay.afterSale(sold,after(CASH,revised));
            assertEquals(REPLACEMENT_FROM_REFRESHED_CASH,changed.action());
            assertEquals(first.decisionId(),changed.decisionId());
            assertNotEquals(first.planId(),changed.planId());
        }
    }

    @Test void lateOrPartialConfirmationNeverFundsTheNextObservationOnReplay() {
        var p = pendingSwitch();
        var refresh = after(CASH,NEXT);
        for (var offset : List.of(-1L,0L,1L)) {
            var at = refresh.frame().observedAt().plusNanos(offset);
            for (var phase : List.of(Phase.PARTIAL,Phase.FILLED)) {
                var partial = phase == Phase.PARTIAL;
                var sold = new Sale("test",p.exit().decisionId(),"lot-OLD","OLD",phase,
                        partial ? 9 : 10,partial ? 1 : 0,at,true);
                var expected = partial ? WAIT_FOR_RECONCILIATION
                        : offset < 0 ? REPLACEMENT_FROM_REFRESHED_CASH : STAY_IN_CASH;
                assertEquals(expected,pendingSwitch().afterSale(sold,refresh).action());
            }
        }
    }

    @Test void frozenQuantityAppliesBeforeComparingTheRefreshedWinner() {
        var capped = new Candidate("NEXT",100,2,1,NEXT.outlook(),5,5,true);
        var p = pending(List.of(pair("OLD",0,true,FULL,capped)),STEP).orElseThrow();
        var sold = sale(p,Phase.FILLED,10,0);
        var funds = new Funds(2000,2000,2000,2000,0,1);
        var other = new Candidate("OTHER",100,8,1,new Forecast(50,5,5),5,5,true);
        assertEquals(STAY_IN_CASH,p.afterSale(sold,after(funds,NEXT,other)).action());
        assertEquals(STAY_IN_CASH,p.afterSale(sold,after(funds,other,NEXT)).action());
        assertEquals(2,p.afterSale(sold,after(funds,NEXT)).shares());
    }
}
