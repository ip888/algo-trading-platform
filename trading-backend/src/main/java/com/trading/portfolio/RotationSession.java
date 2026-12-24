package com.trading.portfolio;

import java.time.*;
import java.util.*;
import java.util.function.*;
import static com.trading.portfolio.RotationCalibration.*;

/**
 * Single-reader shadow analysis of the existing scan cache. Never called by the order path.
 * No broker, account, position, database, credential or order interface.
 */
public final class RotationSession {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final List<Integer> HORIZONS = List.of(15, 30, 60);
    private static final int MAX_NAMES = 32;
    private static final int RETAIN_DAYS = 90;
    public record Minute(Instant start, double open, double high, double low, double close, long volume) {
        boolean valid() {
            return start != null && start.getEpochSecond() % 60 == 0 && start.getNano() == 0
                    && volume > 0 && low > 0 && Double.isFinite(high)
                    && low <= Math.min(open,close) && high >= Math.max(open,close);
        }
    }
    // Safe to emit. Counts describe forecast coverage, never trading decisions.
    public record Coverage(int targets, int complete, int positiveExcess, int estimates,
                           int matured, int missingOutcomes, int conflicts, int scored, int beatZero) {}
    private record Path(double momentum, double efficiency) {}
    private record PendingLabel(Signal signal, int horizon, Optional<Estimate> estimate) {}
    private record Cell(int horizon, int group) {}
    private static final class Daily {
        private final Signal representative;
        private final DoubleSummaryStatistics returns = new DoubleSummaryStatistics();
        private Instant latest;
        Daily(Signal signal) { representative = signal; }
        void record(double value, Instant now) {
            returns.accept(value);
            latest = now;
        }
    }
    private final Map<Cell,Daily> today = new HashMap<>();
    private final Map<String,Map<Instant,Minute>> series = new HashMap<>();
    private final List<PendingLabel> pending = new ArrayList<>();
    private final List<Label> history = new ArrayList<>();
    private Fit fit;
    private Instant bell, last;
    private int conflicts;

    public static Thread start(Function<Instant,Optional<Instant>> sessionClose,
                               Supplier<String> targets, Function<String,Optional<Minute>> cache,
                               Consumer<Coverage> publish, Runnable failure) {
        return Thread.ofVirtual().name("release-c-observation").start(() -> {
            var study = new RotationSession();
            Instant retry = Instant.EPOCH;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    var now = Instant.now();
                    var close = sessionClose.apply(now);
                    if (close.isPresent()) study.sample(now,close.get(),targets.get(),cache).ifPresent(publish);
                } catch (RuntimeException unavailable) {
                    if (Instant.now().isAfter(retry)) {
                        retry = Instant.now().plusSeconds(300);
                        failure.run();
                    }
                }
                try { Thread.sleep(10_000); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            }
        });
    }

    Optional<Coverage> sample(Instant now, Instant close, String universe,
                              Function<String,Optional<Minute>> cache) {
        var day = now.atZone(ET).toLocalDate();
        Instant open = day.atTime(9,30).atZone(ET).toInstant();
        if (day.getDayOfWeek().getValue() > 5 || now.isBefore(open) || !now.isBefore(close)
                || !(day.atTime(13,0).atZone(ET).toInstant().equals(close)
                || day.atTime(16,0).atZone(ET).toInstant().equals(close))) return Optional.empty();
        if (!close.equals(bell)) {
            if (bell != null && !open.isAfter(bell)) return Optional.empty();
            // Fit weights each session equally within a cell. Retain only the daily means.
            // Quarantine the entire session if a completed bar was revised.
            if (conflicts == 0) today.forEach((k,v) -> history.add(
                    new Label(v.representative,k.horizon,v.latest,v.returns.getAverage())));
            today.clear();
            history.removeIf(y -> y.signal().day().isBefore(day.minusDays(RETAIN_DAYS)));
            fit = new Fit(day, history);
            series.clear();
            pending.clear();
            conflicts = 0;
            bell = close;
            last = open;
        }
        var names = new TreeSet<String>();
        if (universe != null && !universe.isBlank()) {
            for (String s : universe.split(",",-1)) {
                if (!s.matches("[A-Z]{1,8}") || !names.add(s) || names.size() > MAX_NAMES)
                    throw new IllegalArgumentException("Invalid scan universe");
            }
        }
        var watch = new TreeSet<>(names);
        watch.addAll(List.of("SPY","QQQ"));
        for (var p : pending) watch.add(p.signal.symbol());
        for (String symbol : watch) {
            var bar = cache.apply(symbol).orElse(null);
            if (bar == null || !bar.valid() || bar.start.isBefore(open)
                    || bar.start.plusSeconds(60).isAfter(now) || bar.start.isBefore(now.minusSeconds(300))) continue;
            if (series.size() >= 64 && !series.containsKey(symbol)) continue;
            var tape = series.computeIfAbsent(symbol, k -> new HashMap<>());
            if (!tape.containsKey(bar.start)) tape.put(bar.start,bar);
            else if (tape.get(bar.start) != null && !bar.equals(tape.get(bar.start))) {
                tape.put(bar.start,null);
                conflicts++;
            }
        }
        long elapsed = Duration.between(open,now).toSeconds();
        Instant at = open.plusSeconds(elapsed / 300 * 300);
        // Allow the final minute to reach the cache. Never pull a later bar into this signal.
        if (elapsed % 300 < 45 || !at.isAfter(last)) return Optional.empty();
        last = at;
        int matured=0, missing=0, complete=0, positive=0, estimates=0, scored=0, beatZero=0;
        for (var it = pending.iterator(); it.hasNext();) {
            var p = it.next();
            if (p.signal.through(p.horizon).isAfter(at)) continue;
            it.remove();
            var entry = p.signal.at().plusSeconds(300);
            var tape = series.get(p.signal.symbol());
            if (!continuous(tape,entry,p.horizon+5)) { missing++; continue; }
            double gross = (tape.get(entry.plusSeconds(60L*p.horizon)).open / tape.get(entry).open - 1)*10000;
            if (!Double.isFinite(gross) || Math.abs(gross)>=10000) { missing++; continue; }
            today.computeIfAbsent(new Cell(p.horizon,p.signal.cell()),k -> new Daily(p.signal))
                    .record(gross,now);
            if (p.estimate.isPresent()) {
                scored++;
                if (Math.abs(gross - p.estimate.get().forecast().forwardBps()) < Math.abs(gross)) beatZero++;
            }
            matured++;
        }
        Path spy = path("SPY",at), qqq = path("QQQ",at);
        if (spy != null && qqq != null) {
            double benchmark = (spy.momentum + qqq.momentum)/2;
            for (String symbol : names) {
                Path path = path(symbol,at);
                if (path == null) continue;
                double excess = path.momentum - benchmark;
                if (Math.abs(excess)>=1) continue;
                var signal = new Signal(Feed.SCAN_CACHE,symbol,at,close,path.momentum,excess,path.efficiency);
                complete++;
                if (excess>0 && path.momentum>0) positive++;
                for (int h : HORIZONS) {
                    if (!signal.through(h).isBefore(close)) continue;
                    var estimate = fit.estimate(signal,h,5);
                    if (estimate.isPresent()) estimates++;
                    pending.add(new PendingLabel(signal,h,estimate));
                }
            }
        }
        return Optional.of(new Coverage(names.size(),complete,positive,estimates,matured,missing,conflicts,scored,beatZero));
    }

    private static boolean continuous(Map<Instant,Minute> tape, Instant start, int minutes) {
        if (tape == null) return false;
        for (int i=0; i<minutes; i++) if (tape.get(start.plusSeconds(60L*i)) == null) return false;
        return true;
    }

    private Path path(String symbol, Instant at) {
        var tape = series.get(symbol);
        var start = at.minusSeconds(1800);
        if (!continuous(tape,start,30)) return null;
        double first = tape.get(start).open, prev = first, distance = 0;
        for (int i=4; i<30; i+=5) {
            double end = tape.get(start.plusSeconds(i*60L)).close;
            distance += Math.abs(end-prev);
            prev = end;
        }
        double change = prev/first-1;
        if (Math.abs(change)>=1 || !Double.isFinite(distance)) return null;
        return new Path(change,distance==0 ? 0 : Math.min(1,Math.abs(prev-first)/distance));
    }
}
