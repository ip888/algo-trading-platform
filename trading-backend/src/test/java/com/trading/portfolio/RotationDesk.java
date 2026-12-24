package com.trading.portfolio;

import java.time.*;
import java.util.*;
import static com.trading.portfolio.CapitalRotation.*;
import static com.trading.portfolio.RotationMarket.*;

/** Models handoff in offline replay. A restarted simulation has no replacement ticket. */
final class RotationDesk {
    private Map<String,Snapshot> previous = Map.of();
    private Instant last;
    private Instant expires;
    private Pending waiting;
    private String amendment;
    private Sale receipt;
    private String soldLot;
    private Set<String> remaining;

    boolean reserved(Instant now) {
        if (waiting!=null && !now.isBefore(expires)) abandon();
        return waiting!=null;
    }
    private void abandon() {
        waiting=null; receipt=null; amendment=null; remaining=null; soldLot=null;
        previous=Map.of();
    }
    void record(String lot,String amend,String targetClient,Instant fill,int shares) {
        if (waiting==null || !soldLot.equals(lot)) return;
        if (amendment==null || !amendment.equals(amend) || !amendment.equals(targetClient)
                || shares!=waiting.exit().shares() || fill==null || !fill.isBefore(last.plus(STEP))) {
            abandon();
            return;
        }
        var p=waiting.exit();
        var confirmed=new Sale(owner,p.decisionId(),lot,p.symbol(),Phase.FILLED,shares,0,fill,true);
        if (receipt!=null && !receipt.equals(confirmed)) {
            abandon();
            return;
        }
        receipt=confirmed;
    }
    private String owner;
    record Decision(Proposal proposal,Pending ticket) {}
    void submitted(Decision decision, Frame frame, List<Holding> holdings, String clientId) {
        var pending=decision.ticket;
        if (pending==null || clientId==null || clientId.isBlank() || !pending.exit().equals(decision.proposal))
            throw new IllegalStateException("Missing replacement ownership");
        var held=new HashSet<String>();
        for (var h:holdings) {
            if (h.symbol().equals(pending.exit().symbol())) soldLot=h.lot();
            else held.add(h.lot());
        }
        if (soldLot==null) throw new IllegalStateException("Missing original holding");
        remaining=Set.copyOf(held);
        waiting=pending; owner=frame.account(); amendment=clientId;
        expires=frame.observedAt().plus(STEP).plusSeconds(60);
        previous=Map.of();
    }
    Optional<Decision> decide(Frame f,List<Holding> held,List<Candidate> choices) {
        if (!f.usable() || (last!=null && !f.observedAt().isAfter(last))) return Optional.empty();
        if (reserved(f.asOf())) {
            if (receipt==null) return Optional.empty();
            var authorized=waiting; var sold=receipt; var expected=remaining;
            abandon();
            last=f.observedAt();
            var ids=new HashSet<String>();
            for (var h:held) if (!ids.add(h.lot())) return Optional.empty();
            if (!expected.equals(ids)) return Optional.empty();
            return Optional.of(new Decision(authorized.afterSale(sold,new Snapshot(f,null,choices)),null));
        }
        last=f.observedAt();
        var current=new HashMap<String,Snapshot>();
        for (var h:held) {
            if (current.put(h.lot(),new Snapshot(f,h,choices))!=null) {
                previous=Map.of(); return Optional.empty();
            }
        }
        var before=previous;
        previous=Map.copyOf(current);
        if (current.isEmpty() || !before.keySet().equals(current.keySet())) return Optional.empty();
        var pairs=current.keySet().stream().sorted().map(id -> new Pair(before.get(id),current.get(id))).toList();
        var proposal=CapitalRotation.select(pairs,STEP);
        var ticket=proposal.action()==Action.EXIT_FOR_SWITCH
                ? CapitalRotation.pending(pairs,STEP).orElseThrow() : null;
        return Optional.of(new Decision(proposal,ticket));
    }
}
