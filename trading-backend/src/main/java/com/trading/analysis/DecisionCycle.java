package com.trading.analysis;

import com.trading.api.model.Bar;
import com.trading.api.model.LiveBarQuality;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Supplier;

/** One immutable observation frontier for NEW exposure. Risk and broker operations
 * always run on the live clock, outside the strategy scope. */
public record DecisionCycle(Instant through, Phase phase) {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final ScopedValue<Instant> FRONTIER = ScopedValue.newInstance();
    public enum Phase { WAIT_DATA, EXIT_ONLY, READY }

    public static DecisionCycle at(Instant at, EntryRegimePolicy.Decision decision) {
        var phase = decision == null || !decision.known() || decision.regime() == null
                ? Phase.WAIT_DATA : decision.admits(decision.regime()) ? Phase.READY : Phase.EXIT_ONLY;
        return new DecisionCycle(at.truncatedTo(ChronoUnit.MINUTES), phase);
    }

    public boolean ready() { return phase == Phase.READY; }

    // Bind only the synchronous signal calculation. A throw also ends the scope.
    public <T> T signal(Supplier<T> calculation) {
        if (!ready()) throw new IllegalStateException("Entry data not ready");
        return ScopedValue.where(FRONTIER, through).call(calculation::get);
    }

    public static Instant frontier() { return FRONTIER.isBound() ? FRONTIER.get() : null; }

    public static Instant end(Instant start, String frame) {
        return switch (frame) {
            case "1Min" -> start.plusSeconds(60);
            case "5Min" -> start.plusSeconds(300);
            case "15Min" -> start.plusSeconds(900);
            case "1Hour" -> start.plusSeconds(3600);
            case "1Day" -> start.atZone(ET).toLocalDate().plusDays(1).atStartOfDay(ET).toInstant();
            default -> throw new IllegalArgumentException("Unsupported bar interval");
        };
    }

    public static List<Bar> history(List<Bar> bars, String frame) {
        var cut = frontier();
        return cut == null ? bars : completed(bars, frame, cut);
    }

    /** Chronological input only. Never sort around reversals or fill gaps with old prices. */
    public static List<Bar> completed(List<Bar> bars, String frame, Instant cut) {
        if (bars == null || bars.isEmpty()) return List.of();
        int count = 0;
        Instant prior = null;
        for (var bar : bars) {
            if (bar == null || bar.timestamp() == null
                    || (prior != null && !bar.timestamp().isAfter(prior)))
                throw new IllegalArgumentException("Malformed or unordered bars");
            prior = bar.timestamp();
            if (!end(prior, frame).isAfter(cut)) count++;
        }
        return List.copyOf(bars.subList(0, count));
    }

    /** One cursor per profile, shared by main and scalp. On live startup ignore
     * already closed bars. Broker intent persistence remains authoritative. */
    public static final class Cursor {
        private final Instant start;
        private final Map<String, Instant> consumed = new HashMap<>();
        public Cursor(Instant start) { this.start = start; }

        public boolean take(String symbol, Instant end) {
            if (!end.isAfter(consumed.getOrDefault(symbol, start))) return false;
            consumed.put(symbol, end);
            return true;
        }
    }

    public enum Outcome { NEW_BAR, WAIT_BAR, REPEATED, STALE_BAR, INVALID_BAR }
    public record Event(Outcome outcome, Bar bar) {}

    /** Snapshot selection is separate from execution-time freshness checks. */
    public Event next(String symbol, List<Bar> bars, Instant received, Cursor cursor) {
        if (!ready() || bars == null || bars.isEmpty()) return new Event(Outcome.WAIT_BAR, null);
        if (received.isBefore(through)) return new Event(Outcome.INVALID_BAR, null);
        for (var bar : bars) {
            if (bar == null || bar.timestamp() == null || bar.timestamp().isAfter(received)
                    || !bar.timestamp().equals(bar.timestamp().truncatedTo(ChronoUnit.MINUTES)))
                return new Event(Outcome.INVALID_BAR, null);
        }
        List<Bar> closed;
        try { closed = completed(bars, "1Min", through); }
        catch (IllegalArgumentException invalid) { return new Event(Outcome.INVALID_BAR, null); }
        if (closed.isEmpty()) return new Event(Outcome.WAIT_BAR, null);
        var bar = closed.getLast();
        var open = through.atZone(ET).toLocalDate().atTime(9, 30).atZone(ET).toInstant();
        if (bar.timestamp().isBefore(open)) return new Event(Outcome.WAIT_BAR, null);
        if (LiveBarQuality.assess(bar, received) == LiveBarQuality.STALE)
            return new Event(Outcome.STALE_BAR, null);
        if (LiveBarQuality.completedMinute(List.of(bar), received) == null)
            return new Event(Outcome.INVALID_BAR, null);
        if (!cursor.take(symbol, end(bar.timestamp(), "1Min"))) return new Event(Outcome.REPEATED, null);
        return new Event(Outcome.NEW_BAR, bar);
    }
}
