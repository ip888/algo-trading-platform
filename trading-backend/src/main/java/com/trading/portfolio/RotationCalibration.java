package com.trading.portfolio;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

/**
 * Forward gross-return calibration, independent of any account or order interface.
 * Returns are measured from the next five-minute open. Execution costs belong to
 * CapitalRotation, never to the response variable here.
 */
public final class RotationCalibration {
    private RotationCalibration() {}
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final int MIN_DAYS = 20;
    private static final int PRIOR_DAYS = 20;

    public enum Feed { DEVELOPMENT, IEX, SIP, SCAN_CACHE }
    public record Signal(Feed feed, String symbol, Instant at, Instant close,
                         double momentum, double excess, double efficiency) {
        public Signal {
            if (feed == null || symbol == null || !symbol.matches("[A-Z]{1,8}")
                    || at == null || close == null || !Double.isFinite(momentum)
                    || !Double.isFinite(excess) || !Double.isFinite(efficiency)
                    || Math.abs(momentum) >= 1 || Math.abs(excess) >= 1 || efficiency < 0 || efficiency > 1)
                throw new IllegalArgumentException("Invalid signal");
            var local = at.atZone(ET);
            var bell = close.atZone(ET);
            if (local.getDayOfWeek().getValue() > 5 || local.getSecond() != 0 || local.getNano() != 0
                    || local.getMinute() % 5 != 0 || local.toLocalTime().toSecondOfDay() < 10*3600
                    || !local.toLocalDate().equals(bell.toLocalDate()) || !at.isBefore(close)
                    || (bell.getHour() != 13 && bell.getHour() != 16) || bell.getMinute() != 0 || bell.getSecond() != 0 || bell.getNano() != 0)
                throw new IllegalArgumentException("Not a regular completed interval");
        }
        LocalDate day() { return at.atZone(ET).toLocalDate(); }
        // Coarse groups fixed before the replay. Never interpret a rank as bps.
        int cell() {
            int minutes = at.atZone(ET).toLocalTime().toSecondOfDay() / 60 - 570;
            return (minutes < 120 ? 0 : minutes < 240 ? 4 : 8)
                    + (momentum - excess > 0 ? 2 : 0)
                    + (momentum > 0 && excess > 0 && efficiency >= 0.5 ? 1 : 0);
        }
        Instant through(int minutes) {
            if (minutes != 15 && minutes != 30 && minutes != 60)
                throw new IllegalArgumentException("Unknown horizon");
            return at.plus(Duration.ofMinutes(minutes + 10L));
        }
    }

    public record Label(Signal signal, int minutes, Instant available, double grossBps) {
        public Label {
            if (signal == null || available == null || available.isBefore(signal.through(minutes))
                    || signal.through(minutes).isAfter(signal.close)
                    || !Double.isFinite(grossBps) || Math.abs(grossBps) >= 10_000)
                throw new IllegalArgumentException("Invalid forward label");
        }
    }

    /** Complete research input. Never manufacture neutral scores for missing histories. */
    public record Lot(Signal signal, String id, Instant opened, int shares, double mark,
                      double exitBps, boolean exitPermitted) {}
    public record Alternative(Signal signal, double limit, int approved, int minimum,
                              double entryBps, double exitBps, double correlationBps, boolean approvedByRisk) {}

    private record Key(Feed feed, String symbol, Instant at, int minutes) {}
    private record Bucket(Feed feed, int minutes, int cell) {}
    public record Estimate(int sessions, LocalDate trainedThrough, CapitalRotation.Forecast forecast) {}

    /** Build a new immutable fit at the start of each day. No reuse across days or feeds. */
    public static final class Fit {
        private final LocalDate day;
        private final Map<Bucket, Map<LocalDate, DoubleSummaryStatistics>> cells = new HashMap<>();

        public Fit(LocalDate day, Collection<Label> labels) {
            this.day = Objects.requireNonNull(day);
            var cutoff = day.atStartOfDay(ET).toInstant();
            var seen = new HashMap<Key, Label>();
            for (var label : labels) {
                var x = label.signal;
                if (!x.day().isBefore(day) || !label.available.isBefore(cutoff)) continue;
                var key = new Key(x.feed, x.symbol, x.at, label.minutes);
                var existing = seen.putIfAbsent(key, label);
                if (existing != null) {
                    if (!existing.equals(label)) throw new IllegalArgumentException("Conflicting observations");
                    continue;
                }
                var bucket = new Bucket(x.feed, label.minutes, x.cell());
                cells.computeIfAbsent(bucket, ignored -> new TreeMap<>())
                        .computeIfAbsent(x.day(), ignored -> new DoubleSummaryStatistics()).accept(label.grossBps);
            }
        }

        /** Bind time, feed and horizon before allowing either side of a comparison. */
        public Optional<CapitalRotation.Snapshot> snapshot(CapitalRotation.Frame frame, Lot lot,
                                                            List<Alternative> options) {
            if (frame == null || !frame.usable() || lot == null || lot.signal == null || options == null)
                return Optional.empty();
            var x = lot.signal;
            int h = (int) frame.horizon().toMinutes();
            if (!x.at.equals(frame.observedAt()) || frame.exitDeadline().isAfter(x.close)
                    || x.through(h).isAfter(frame.exitDeadline())) return Optional.empty();
            var incumbent = estimate(x,h,lot.exitBps);
            if (incumbent.isEmpty()) return Optional.empty();
            var held = new CapitalRotation.Holding(x.symbol,lot.id,lot.opened,lot.shares,lot.mark,
                    incumbent.get().forecast,lot.exitPermitted);
            if (!held.valid(frame)) return Optional.empty();
            var candidates = new ArrayList<CapitalRotation.Candidate>();
            var symbols = new HashSet<String>();
            symbols.add(x.symbol);
            for (var a : options) {
                if (a == null || a.signal == null || x.feed != a.signal.feed || !x.at.equals(a.signal.at)
                        || !x.close.equals(a.signal.close) || !symbols.add(a.signal.symbol)) return Optional.empty();
                var other = estimate(a.signal,h,a.exitBps);
                if (other.isEmpty()) return Optional.empty();
                var c = new CapitalRotation.Candidate(a.signal.symbol,a.limit,a.approved,a.minimum,
                        other.get().forecast,a.entryBps,a.correlationBps,a.approvedByRisk);
                if (!c.valid()) return Optional.empty();
                candidates.add(c);
            }
            return Optional.of(new CapitalRotation.Snapshot(frame,held,candidates));
        }

        public Optional<Estimate> estimate(Signal x, int minutes, double oneWayExitBps) {
            if (!x.day().equals(day) || x.through(minutes).isAfter(x.close)
                    || !Double.isFinite(oneWayExitBps) || oneWayExitBps <= 0 || oneWayExitBps >= 10_000)
                return Optional.empty();
            var byDay = cells.get(new Bucket(x.feed, minutes, x.cell()));
            if (byDay == null || byDay.size() < MIN_DAYS) return Optional.empty();
            // Equal weight per day even if many instruments or repeated scans move together.
            int n = byDay.size();
            double mean = byDay.values().stream().mapToDouble(DoubleSummaryStatistics::getAverage)
                    .average().orElseThrow();
            double ss = byDay.values().stream().mapToDouble(v -> {
                double d = v.getAverage() - mean;
                return d*d;
            }).sum();
            double shrink = (double)n / (n + PRIOR_DAYS);
            double uncertainty = Math.sqrt(ss / (n - 1) / n);
            var forecast = new CapitalRotation.Forecast(mean * shrink, uncertainty, oneWayExitBps,
                    new CapitalRotation.Origin(x,minutes));
            return Optional.of(new Estimate(n, Collections.max(byDay.keySet()), forecast));
        }
    }
}
