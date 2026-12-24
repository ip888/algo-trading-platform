package com.trading.portfolio;

import com.trading.risk.CapitalAllocation;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Set;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * One account, one completed decision interval, at most one proposal.
 * Pure research policy. No order client, scheduler, database or live activation flag.
 * Forecasts must be calibrated forward returns from the current mark on the SAME
 * horizon. A momentum rank, historical P&L and the original lot cost are not forecasts.
 */
public final class CapitalRotation {
    private CapitalRotation() {}

    public enum Action { HOLD, ADD_FROM_CASH, EXIT_ONLY, EXIT_FOR_SWITCH, WAIT_FOR_RECONCILIATION,
                         STAY_IN_CASH, REPLACEMENT_FROM_REFRESHED_CASH }
    public enum Phase { NONE, SUBMITTED, PARTIAL, UNKNOWN, FILLED, CANCELED, REJECTED }

    // Optional allocation cannot outrank any incumbent's protective work.
    public record Safety(boolean knownEntryRegime, boolean entriesAllowed, boolean protectionVerified,
                         boolean reconciled, boolean noUnresolvedIntents, boolean noUrgentOrEodWork,
                         boolean noPendingAmendments, boolean orderInventoryComplete,
                         boolean executionCostsWithinModel) {
        boolean clear() {
            return knownEntryRegime && entriesAllowed && protectionVerified && reconciled
                    && noUnresolvedIntents && noUrgentOrEodWork && noPendingAmendments
                    && orderInventoryComplete && executionCostsWithinModel;
        }
    }

    public record Funds(double equity, double cash, double buyingPower, double nonMarginBuyingPower,
                        double reserveFraction, int freeSlots) {
        boolean valid() {
            return positive(equity) && nonnegative(cash) && nonnegative(buyingPower)
                    && nonnegative(nonMarginBuyingPower) && CapitalAllocation.validFraction(reserveFraction)
                    && freeSlots >= 0;
        }
    }

    /** Times are supplied by the caller's clock. cutoff already incorporates the session calendar. */
    public record Frame(String account, Instant asOf, Instant observedAt, Instant entryCutoff,
                        Instant exitDeadline, Duration horizon, Safety safety, Funds funds) {
        boolean usable() {
            return name(account) && asOf != null && observedAt != null && !observedAt.isAfter(asOf)
                    && Duration.between(observedAt, asOf).compareTo(Duration.ofSeconds(60)) <= 0
                    && entryCutoff != null && exitDeadline != null && entryCutoff.isBefore(exitDeadline)
                    && asOf.isBefore(entryCutoff) && horizon != null && (horizon.equals(Duration.ofMinutes(15))
                    || horizon.equals(Duration.ofMinutes(30)) || horizon.equals(Duration.ofMinutes(60)))
                    && Duration.between(asOf, exitDeadline).compareTo(horizon) > 0
                    && safety != null && safety.clear() && funds != null && funds.valid();
        }
    }

    // Keep the signal identity through selection and the post-sale refresh.
    // A null origin is reserved for fully synthetic, uncalibrated research fixtures.
    public record Origin(RotationCalibration.Signal signal, int minutes) {
        boolean matches(Frame frame, String symbol) {
            return signal != null && signal.symbol().equals(symbol) && signal.at().equals(frame.observedAt)
                    && frame.horizon.equals(Duration.ofMinutes(minutes))
                    && !signal.through(minutes).isAfter(frame.exitDeadline)
                    && !frame.exitDeadline.isAfter(signal.close());
        }
    }

    public record Forecast(double forwardBps, double uncertaintyBps, double exitCostBps, Origin origin) {
        public Forecast(double forwardBps, double uncertaintyBps, double exitCostBps) {
            this(forwardBps, uncertaintyBps, exitCostBps, null);
        }
        boolean aligned(Frame frame, String symbol, Forecast reference) {
            if (origin == null || reference.origin == null) return origin == reference.origin;
            return origin.matches(frame, symbol) && reference.origin.signal != null
                    && origin.signal.feed() == reference.origin.signal.feed()
                    && origin.signal.close().equals(reference.origin.signal.close());
        }

        boolean valid() {
            return Double.isFinite(forwardBps) && Math.abs(forwardBps) < 10_000
                    && nonnegative(uncertaintyBps) && uncertaintyBps < 10_000
                    && positive(exitCostBps) && exitCostBps < 10_000;
        }
    }

    public record Holding(String symbol, String lot, Instant opened, int shares, double mark,
                          Forecast outlook, boolean discretionaryExitPermitted) {
        boolean valid(Frame frame) {
            return ticker(symbol) && name(lot) && opened != null && opened.isBefore(frame.asOf)
                    && shares > 0 && positive(mark) && positive(shares * mark)
                    && shares * mark <= frame.funds.equity && outlook != null && outlook.valid();
        }
    }

    /**
     * Entry, correlation, portfolio risk, stop and sizing checks are mandatory upstream.
     * approvedShares excludes cash and slot constraints, which are applied again here.
     */
    public record Candidate(String symbol, double limit, int approvedShares, int minimumShares,
                            Forecast outlook, double entryCostBps, double correlationPenaltyBps,
                            boolean entryAndRiskApproved) {
        boolean valid() {
            return ticker(symbol) && positive(limit) && approvedShares > 0 && minimumShares > 0
                    && minimumShares <= approvedShares && outlook != null && outlook.valid()
                    && positive(entryCostBps) && entryCostBps < 10_000 && nonnegative(correlationPenaltyBps)
                    && correlationPenaltyBps < 10_000 && positive(unitCost() * approvedShares);
        }
        double unitCost() { return limit * (1 + entryCostBps / 10_000); }
        double netBps() {
            return outlook.forwardBps - outlook.uncertaintyBps - entryCostBps
                    - outlook.exitCostBps - correlationPenaltyBps;
        }
        int affordable(Funds f) {
            if (f.freeSlots == 0) return 0;
            double capacity = CapitalAllocation.maxCashFundedShares(unitCost(), f.equity, f.cash,
                    Math.min(f.buyingPower, f.nonMarginBuyingPower), f.reserveFraction);
            int shares = (int) Math.floor(Math.min(approvedShares, capacity));
            return shares >= minimumShares ? shares : 0;
        }
    }

    public record Snapshot(Frame frame, Holding holding, List<Candidate> alternatives) {
        public Snapshot {
            alternatives = List.copyOf(alternatives);
        }
    }

    /** One decision can have revised replacement terms. A new plan never permits a second buy. */
    public record Proposal(Action action, String symbol, int shares, String alternative,
                           String reason, String decisionId, String planId) {
        private Proposal(Action action, String symbol, int shares, String alternative,
                         String reason, String decisionId) {
            this(action, symbol, shares, alternative, reason, decisionId, decisionId);
        }
    }

    private record Pick(Candidate candidate, int shares, double advantage) {
        String terms() {
            return "/" + shares + "/" + candidate.minimumShares + "/" + candidate.approvedShares
                    + "/" + Double.toHexString(candidate.limit) + "/" + Double.toHexString(candidate.entryCostBps);
        }
    }

    private record SwitchLimit(String symbol, int shares, double notional) {
        static SwitchLimit from(Pick pick) {
            return new SwitchLimit(pick.candidate.symbol, pick.shares, pick.shares * pick.candidate.unitCost());
        }

        int constrain(Candidate c, int quantity) {
            // A competing name can veto the frozen target but can never replace it.
            if (!symbol.equals(c.symbol)) return quantity;
            int n = Math.min(shares, quantity);
            if (n * c.unitCost() > notional) n = (int) Math.floor(notional / c.unitCost());
            return n * c.unitCost() <= notional ? n : 0;
        }
    }

    private static Pick best(Snapshot s, boolean cash) {
        return best(s, cash, null);
    }

    private static Pick best(Snapshot s, boolean cash, SwitchLimit limit) {
        Pick best = null;
        for (var c : s.alternatives) {
            if (!c.entryAndRiskApproved || c.symbol.equals(s.holding.symbol) || c.netBps() <= 0) continue;
            // Never label expected sale proceeds spendable. Compare at most one marked sleeve.
            int quantity = cash ? c.affordable(s.frame.funds) :
                    Math.min(c.approvedShares, (int) Math.floor(s.holding.mark * s.holding.shares / c.unitCost()));
            if (limit != null) quantity = limit.constrain(c, quantity);
            if (quantity < c.minimumShares) continue;
            double gain = quantity * c.limit * (c.netBps() / 10_000);
            if (!positive(gain)) continue;
            if (best == null || gain > best.advantage
                    || (gain == best.advantage && c.symbol.compareTo(best.candidate.symbol) < 0))
                best = new Pick(c, quantity, gain);
        }
        return best;
    }

    private static boolean ready(Snapshot s) {
        return s != null && s.frame != null && s.frame.usable() && s.holding != null
                && s.holding.valid(s.frame) && s.holding.outlook.aligned(s.frame,s.holding.symbol,s.holding.outlook)
                && s.alternatives.stream().allMatch(c -> c.valid() && c.outlook.aligned(s.frame,c.symbol,s.holding.outlook))
                && s.alternatives.stream().map(Candidate::symbol).distinct().count() == s.alternatives.size();
    }

    private static Proposal idle(Action action, String reason) {
        return new Proposal(action, "", 0, "", reason, "");
    }

    /** Bind a replay to the observed interval and its exact authorization, independent of poll time. */
    private static Proposal propose(Snapshot s, Duration cadence, Action action, String symbol, int shares, Pick pick) {
        String alternative = action == Action.EXIT_FOR_SWITCH ? pick.candidate.symbol : "";
        var origin = s.holding.outlook.origin;
        String scope = String.join("/", "rotation-v2", s.frame.account, s.holding.lot, s.holding.symbol,
                s.holding.opened.toString(), s.frame.observedAt.toString(), cadence.toString(),
                s.frame.horizon.toString(), s.frame.entryCutoff.toString(), s.frame.exitDeadline.toString(),
                origin == null ? "synthetic" : origin.signal.feed().name() + "/" + origin.signal.close(),
                action.name(), symbol, Integer.toString(shares), alternative);
        if (pick != null) scope += pick.terms();
        return new Proposal(action, symbol, shares, alternative, "net_advantage", fingerprint(scope));
    }

    private static String fingerprint(String scope) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(scope.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Compare two consecutive completed windows. Identical polls never establish persistence. */
    private static Proposal evaluate(Snapshot previous, Snapshot current, Duration cadence) {
        if (!ready(previous) || !ready(current)) return idle(Action.HOLD, "unsafe_or_incomplete");
        var f = current.frame;
        var h = current.holding;
        if (!(Duration.ofMinutes(1).equals(cadence) || Duration.ofMinutes(5).equals(cadence))
                || !Duration.between(previous.frame.observedAt, f.observedAt).equals(cadence)
                || !f.asOf.isAfter(previous.frame.asOf)
                || !f.account.equals(previous.frame.account) || !f.horizon.equals(previous.frame.horizon)
                || !f.entryCutoff.equals(previous.frame.entryCutoff) || !f.exitDeadline.equals(previous.frame.exitDeadline)
                || !h.lot.equals(previous.holding.lot) || !h.symbol.equals(previous.holding.symbol)
                || !h.opened.equals(previous.holding.opened) || h.shares != previous.holding.shares)
            return idle(Action.HOLD, "not_consecutive");
        var add = best(current, true);
        if (add != null) {
            var before = best(previous, true);
            if (before != null && before.candidate.symbol.equals(add.candidate.symbol))
                return propose(current, cadence, Action.ADD_FROM_CASH, add.candidate.symbol, add.shares, add);
            return idle(Action.HOLD, "cash_signal_not_persistent");
        }
        if (!h.discretionaryExitPermitted || !previous.holding.discretionaryExitPermitted
                || Duration.between(h.opened, f.asOf).compareTo(Duration.ofHours(1)) < 0)
            return idle(Action.HOLD, "protected_or_young");
        var replacement = best(current, false);
        var prior = best(previous, false);
        if (replacement != null && prior != null && best(previous, true) == null
                && replacement.candidate.symbol.equals(prior.candidate.symbol)
                && beatsHolding(current, replacement) && beatsHolding(previous, prior)) {
            return propose(current, cadence, Action.EXIT_FOR_SWITCH, h.symbol, h.shares, replacement);
        }
        if (beatsHolding(current, null) && beatsHolding(previous, null))
            return propose(current, cadence, Action.EXIT_ONLY, h.symbol, h.shares, null);
        return idle(Action.HOLD, "no_persistent_advantage");
    }

    /**
     * Run once per account interval. Every held lot must be represented by one
     * snapshot pair. Do not fund two proposals with the same unreserved cash.
     */
    public record Pair(Snapshot previous, Snapshot current) {}

    public static Proposal select(List<Pair> portfolio, Duration cadence) {
        return resolve(portfolio, cadence).proposal;
    }

    private record Resolution(Proposal proposal, Snapshot snapshot, Set<String> held) {}

    private static Resolution hold(String reason) {
        return new Resolution(idle(Action.HOLD, reason), null, Set.of());
    }

    private static boolean consistent(Snapshot snapshot, Map<String,Candidate> known) {
        for (var candidate : snapshot.alternatives) {
            var other = known.putIfAbsent(candidate.symbol, candidate);
            if (other != null && !other.equals(candidate)) return false;
        }
        return true;
    }

    private static Snapshot eligible(Snapshot snapshot, Set<String> held) {
        return new Snapshot(snapshot.frame, snapshot.holding,
                snapshot.alternatives.stream().filter(c -> !held.contains(c.symbol)).toList());
    }

    private static Resolution resolve(List<Pair> portfolio, Duration cadence) {
        if (portfolio == null || portfolio.isEmpty()) return hold("no_inventory");
        var lots = new HashSet<String>();
        var held = new HashSet<String>();
        var previousCandidates = new HashMap<String,Candidate>();
        var currentCandidates = new HashMap<String,Candidate>();
        for (var pair : portfolio) {
            if (pair == null || !ready(pair.previous) || !ready(pair.current)
                    || !pair.current.holding.outlook.aligned(pair.current.frame,pair.current.holding.symbol,
                            portfolio.get(0).current.holding.outlook)
                    || !pair.previous.holding.outlook.aligned(pair.previous.frame,pair.previous.holding.symbol,
                            pair.current.holding.outlook)
                    || !pair.current.frame.equals(portfolio.get(0).current.frame)
                    || !pair.previous.frame.equals(portfolio.get(0).previous.frame)
                    || !consistent(pair.previous, previousCandidates) || !consistent(pair.current, currentCandidates)
                    || !lots.add(pair.current.holding.lot) || !held.add(pair.current.holding.symbol))
                return hold("ambiguous_inventory");
        }
        Proposal winner = idle(Action.HOLD, "no_portfolio_advantage");
        Snapshot selected = null;
        double advantage = 0;
        for (var pair : portfolio) {
            var current = eligible(pair.current, held);
            var p = evaluate(eligible(pair.previous, held), current, cadence);
            if ("not_consecutive".equals(p.reason)) return hold("not_consecutive");
            boolean add = p.action == Action.ADD_FROM_CASH;
            if (p.action == Action.HOLD) continue;
            var h = pair.current.holding;
            double delta = add ? best(current, true).advantage
                    : -h.mark * h.shares * ((h.outlook.forwardBps + h.outlook.uncertaintyBps) / 10_000);
            if (p.action == Action.EXIT_FOR_SWITCH) delta += best(current, false).advantage;
            // A funded addition takes precedence over any discretionary liquidation.
            boolean sameTier = add == (winner.action == Action.ADD_FROM_CASH);
            if (positive(delta) && ((add && !sameTier) || (sameTier && (delta > advantage
                    || (delta == advantage && p.decisionId.compareTo(winner.decisionId) < 0))))) {
                winner = p;
                selected = current;
                advantage = delta;
            }
        }
        if (winner.action == Action.EXIT_FOR_SWITCH) {
            // Bind the exclusion set used by afterSale. Apply only after the original tie break.
            String id = fingerprint("switch-v3/" + winner.decisionId + "/"
                    + String.join("/", held.stream().sorted().toList()));
            winner = new Proposal(winner.action, winner.symbol, winner.shares, winner.alternative,
                    winner.reason, id);
        }
        return new Resolution(winner, selected, Set.copyOf(held));
    }

    private static boolean beatsHolding(Snapshot s, Pick pick) {
        var h = s.holding;
        // Upper bound on holding value vs conservative alternative. Model the same
        // liquidation fee at the horizon and today, never a second historical entry fee.
        double hold = h.mark * h.shares * ((h.outlook.forwardBps + h.outlook.uncertaintyBps
                - h.outlook.exitCostBps) / 10_000);
        double sell = -h.mark * h.shares * (h.outlook.exitCostBps / 10_000);
        return sell + (pick == null ? 0 : pick.advantage) > hold;
    }

    public record Sale(String account, String decisionId, String lot, String symbol, Phase phase,
                       int filledShares, int remainingShares, Instant confirmedAt, boolean ledgerMatched) {}

    /** Created only from a fresh two-window decision. A pending switch is never a buy. */
    public static final class Pending {
        private final Snapshot original;
        private final Proposal exit;
        private final Duration cadence;
        private final SwitchLimit limit;
        private final Set<String> held;
        private Pending(Resolution resolution, Duration cadence) {
            this.original = resolution.snapshot;
            this.exit = resolution.proposal;
            this.cadence = cadence;
            this.held = resolution.held;
            this.limit = SwitchLimit.from(best(original, false));
        }
        public Proposal exit() { return exit; }

        public Proposal afterSale(Sale sale, Snapshot updated) {
            if (sale == null || sale.phase != Phase.FILLED || !sale.ledgerMatched
                    || !original.frame.account.equals(sale.account) || !exit.decisionId.equals(sale.decisionId)
                    || !original.holding.lot.equals(sale.lot) || !exit.symbol.equals(sale.symbol)
                    || sale.filledShares != exit.shares || sale.remainingShares != 0
                    || sale.confirmedAt == null || sale.confirmedAt.isBefore(original.frame.asOf))
                return idle(Action.WAIT_FOR_RECONCILIATION, "unconfirmed_or_residual");
            if (updated == null || updated.frame == null || updated.holding != null
                    || !updated.frame.usable() || !updated.frame.account.equals(sale.account)
                    || !updated.frame.observedAt.isAfter(sale.confirmedAt)
                    || !updated.frame.horizon.equals(original.frame.horizon)
                    || !updated.frame.entryCutoff.equals(original.frame.entryCutoff)
                    || !updated.frame.exitDeadline.equals(original.frame.exitDeadline)
                    || !Duration.between(original.frame.observedAt, updated.frame.observedAt).equals(cadence)
                    || updated.alternatives.stream().anyMatch(c -> c.outlook == null
                            || !c.outlook.aligned(updated.frame,c.symbol,original.holding.outlook))
                    || updated.alternatives.stream().anyMatch(c -> !c.valid() || c.symbol.equals(exit.symbol))
                    || updated.alternatives.stream().map(Candidate::symbol).distinct().count() != updated.alternatives.size())
                return idle(Action.STAY_IN_CASH, "stale_or_unsafe_after_exit");
            var refreshed = eligible(new Snapshot(updated.frame, original.holding, updated.alternatives), held);
            var candidate = best(refreshed, true, limit);
            if (candidate == null || !candidate.candidate.symbol.equals(exit.alternative))
                return idle(Action.STAY_IN_CASH, "candidate_or_funding_changed");
            String decision = exit.decisionId + "/replacement";
            return new Proposal(Action.REPLACEMENT_FROM_REFRESHED_CASH, exit.alternative,
                    candidate.shares, "", "confirmed_and_revalidated", decision,
                    fingerprint(decision + candidate.terms()));
        }
    }

    public static Optional<Pending> pending(List<Pair> portfolio, Duration cadence) {
        var resolution = resolve(portfolio, cadence);
        if (resolution.proposal.action != Action.EXIT_FOR_SWITCH) return Optional.empty();
        return Optional.of(new Pending(resolution, cadence));
    }

    private static boolean positive(double x) { return Double.isFinite(x) && x > 0; }
    private static boolean nonnegative(double x) { return Double.isFinite(x) && x >= 0; }
    private static boolean ticker(String s) {
        return s != null && s.matches("[A-Z]{1,8}");
    }
    private static boolean name(String s) { return s != null && !s.isBlank() && !s.contains("/"); }
}
