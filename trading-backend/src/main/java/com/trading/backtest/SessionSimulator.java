package com.trading.backtest;

import com.trading.exits.AdaptiveExitEngine;
import com.trading.exits.AdaptiveExitEngine.*;
import com.trading.api.model.Bar;

import java.time.*;
import java.util.*;

/**
 * Long-only historical execution on synchronized, complete regular US sessions.
 * All percentages are fractions except roundTripBps, split equally per side.
 * A decision is made at the end of a five-minute interval, before the next
 * opening price is revealed. Only cash available before intrabar exits may fund buys.
 */
public final class SessionSimulator {
    static final ZoneId ET = ZoneId.of("America/New_York");

    public record Rules(int slots, double allocation, double stop, double target,
                        double maxDayLoss, double roundTripBps, LocalTime flatten) {
        public Rules {
            if (slots < 1 || !(allocation > 0 && allocation <= 1)
                    || !(stop > 0 && stop < 1) || !(target > 0 && Double.isFinite(target))
                    || !(maxDayLoss > 0 && maxDayLoss < 1)
                    || !(roundTripBps >= 0 && roundTripBps < 10000)
                    || flatten.isBefore(LocalTime.of(9,40)) || flatten.isAfter(LocalTime.of(15,55))
                    || flatten.getMinute() % 5 != 0 || flatten.getSecond() != 0 || flatten.getNano() != 0)
                throw new IllegalArgumentException("Invalid session rules");
        }
    }

    public record Candidate(String symbol, String source, double score, Instant asOf) {}
    public enum Exit { STOP, TARGET, DAILY_LOSS, EOD, TIME }
    public enum Reject { STALE, INVALID, HELD, FULL, CASH, COOLDOWN, CUTOFF }
    public record Trade(Candidate signal, int shares, double entry, double exit,
                        Instant exitBar, Exit reason, double costs, double net) {}
    public record Result(double cash, List<Double> equity, List<Trade> trades,
                         Map<Reject,Integer> rejected, boolean halted) {}

    private record Lot(Candidate signal, int shares, double price, Plan plan) {}
    private SessionSimulator() {}

    /** Accepts a decision tape keyed by next-open time. No limit/stop fill in the signal bar. */
    public static Result replay(LocalDate date, Map<String,List<Bar>> tape,
                                Map<Instant,List<Candidate>> decisions, double openingCash, Rules rules) {
        return replay(date,tape,decisions,openingCash,rules,Policy.FIXED);
    }

    static Plan bracket(Policy policy, double price, Rules rules, List<Bar> bars, int i) {
        double range = bars.subList(Math.max(0,i-6),i).stream()
                .mapToDouble(b -> (b.high()-b.low())/b.close()).average().orElse(0);
        return AdaptiveExitEngine.open(policy,price,rules.stop(),rules.target(),range);
    }

    public static Result replay(LocalDate date, Map<String,List<Bar>> tape,
                                Map<Instant,List<Candidate>> decisions, double openingCash, Rules rules,
                                Policy policy) {
        return replay(date,tape,decisions,openingCash,rules,policy,null);
    }

    /** Additional controls for the small-account comparison. Percentages are fractions. */
    public record Controls(double reserve, double minimum, LocalTime lastEntryExclusive,
                           Duration lossPause, Duration winPause) {
        public Controls {
            if (!(reserve>=0 && reserve<1 && minimum>=0 && Double.isFinite(minimum))
                    || lastEntryExclusive==null || lossPause.isNegative() || winPause.isNegative())
                throw new IllegalArgumentException("Invalid execution controls");
        }
    }

    public static Result replay(LocalDate date, Map<String,List<Bar>> tape,
                                Map<Instant,List<Candidate>> decisions, double openingCash, Rules rules,
                                Policy policy, Controls limits) {
        return replayWithExits(date,tape,decisions,openingCash,rules,c -> policy,limits);
    }

    /** Select a plan from the signal only. Once opened, a lot retains its original policy. */
    static Result replayWithExits(LocalDate date, Map<String,List<Bar>> tape,
                                  Map<Instant,List<Candidate>> decisions, double openingCash, Rules rules,
                                  java.util.function.Function<Candidate,Policy> exits, Controls limits) {
        Map<String,Instant> resume = new HashMap<>();
        if (!(openingCash > 0 && Double.isFinite(openingCash)) || tape.isEmpty())
            throw new IllegalArgumentException("Invalid cash or empty universe");
        Instant start = date.atTime(9,30).atZone(ET).toInstant();
        Instant flatten = date.atTime(rules.flatten()).atZone(ET).toInstant();
        tape.values().forEach(day -> checkSession(start, day));
        var positions = new TreeMap<String,Lot>();
        var rejected = new EnumMap<Reject,Integer>(Reject.class);
        var trades = new ArrayList<Trade>();
        var curve = new ArrayList<Double>();
        curve.add(openingCash);
        double rate = rules.roundTripBps()/20000;
        double cash = openingCash;
        double equity = openingCash;
        boolean halted = false;
        for (int i = 1; i < 78; i++) {
            Instant now = start.plusSeconds(i*300L);
            boolean eod = now.equals(flatten);
            if (!halted && !eod) {
                var ranked = new ArrayList<>(decisions.getOrDefault(now,List.of()));
                ranked.sort(Comparator.comparingDouble(Candidate::score).reversed()
                        .thenComparing(Candidate::symbol).thenComparing(Candidate::source));
                for (var c : ranked) {
                    Reject why;
                    if (!now.equals(c.asOf())) why = Reject.STALE;
                    else if (!tape.containsKey(c.symbol()) || !Double.isFinite(c.score())) why = Reject.INVALID;
                    else if (positions.containsKey(c.symbol())) why = Reject.HELD;
                    else if (limits!=null && !now.atZone(ET).toLocalTime().isBefore(limits.lastEntryExclusive()))
                        why = Reject.CUTOFF;
                    else if (now.isBefore(resume.getOrDefault(c.symbol(),Instant.MIN))) why = Reject.COOLDOWN;
                    else if (positions.size() >= rules.slots()) why = Reject.FULL;
                    else {
                        double price = tape.get(c.symbol()).get(i).open();
                        double unit = price * (1 + rate);
                        double budget = Math.min(cash,equity*rules.allocation());
                        double sizingUnit = unit;
                        if (limits!=null) {
                            budget = Math.min(budget,Math.max(0,cash-equity*limits.reserve()));
                            // Never increase the proposed size after a favorable gap.
                            sizingUnit = Math.max(unit,tape.get(c.symbol()).get(i-1).close()*(1+rate));
                        }
                        int shares = (int) Math.floor(budget / sizingUnit);
                        if (limits!=null && shares*price < limits.minimum()) shares=0;
                        if (shares > 0) {
                            cash -= shares*unit;
                            positions.put(c.symbol(), new Lot(c,shares,price,bracket(exits.apply(c),price,rules,tape.get(c.symbol()),i)));
                            continue;
                        }
                        why = Reject.CASH;
                    }
                    rejected.merge(why,1,Integer::sum);
                }
            }

            double marked = 0;
            for (var it = positions.entrySet().iterator(); it.hasNext();) {
                var item = it.next();
                Lot lot = item.getValue();
                Bar bar = tape.get(lot.signal().symbol()).get(i);
                double stop = lot.plan().stop();
                double target = lot.plan().target();
                Exit reason;
                double fill;
                if (halted || eod) {
                    reason = halted ? Exit.DAILY_LOSS : Exit.EOD;
                    fill = bar.open();
                } else if (lot.plan().closeNextOpen()) {
                    reason = Exit.TIME;
                    fill = Math.min(bar.open(),target);
                } else if (bar.open() <= stop) {
                    reason = Exit.STOP;
                    fill = bar.open(); // adverse gaps go through the stop
                } else if (bar.open() >= target) {
                    reason = Exit.TARGET;
                    fill = target; // no improvement assumed on a resting limit
                } else if (bar.low() <= stop) {
                    reason = Exit.STOP; // unknown intrabar ordering, stop wins
                    fill = stop;
                } else if (bar.high() >= target) {
                    reason = Exit.TARGET;
                    fill = target;
                } else {
                    long age = Duration.between(lot.signal().asOf(),now).toMinutes()+5;
                    item.setValue(new Lot(lot.signal(),lot.shares(),lot.price(),lot.plan().afterClose(bar.close(),age)));
                    marked += lot.shares()*bar.close()*(1-rate);
                    continue;
                }
                int n = lot.shares();
                double costs = (fill+lot.price())*n*rate;
                trades.add(new Trade(lot.signal(),n,lot.price(),fill,now,reason,costs,
                        (fill-lot.price())*n-costs));
                if (limits!=null) {
                    // Conservative start at the end of the fill interval.
                    var pause = trades.getLast().net()<=0 ? limits.lossPause() : limits.winPause();
                    resume.put(lot.signal().symbol(),now.plusSeconds(300).plus(pause));
                }
                cash += fill*n*(1-rate);
                it.remove();
            }
            equity = cash+marked;
            curve.add(equity);
            // Close-based breach locks the session. Remaining lots liquidate next open.
            halted |= equity <= openingCash*(1-rules.maxDayLoss());
            if (eod) break;
        }
        return new Result(cash,List.copyOf(curve),List.copyOf(trades),Map.copyOf(rejected),halted);
    }

    static void checkSession(Instant start, List<Bar> bars) {
        if (bars.size() != 78) throw new IllegalArgumentException("Incomplete regular session");
        for (int i=0; i<78; i++) {
            var b = bars.get(i);
            if (!start.plusSeconds(i*300L).equals(b.timestamp())
                    || !(b.low()>0 && b.low()<=Math.min(b.open(),b.close())
                    && Math.max(b.open(),b.close())<=b.high() && Double.isFinite(b.high()))
                    || b.volume() <= 0)
                throw new IllegalArgumentException("Invalid or stale bar at index "+i);
        }
    }
}
