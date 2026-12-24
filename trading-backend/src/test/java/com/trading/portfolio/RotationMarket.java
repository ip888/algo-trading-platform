package com.trading.portfolio;

import java.time.*;
import java.util.*;
import static com.trading.portfolio.RotationCalibration.*;

/** B's cross-sectional common-clock rank and C's separate, prior-session model. */
final class RotationMarket {
    static final ZoneId ET = ZoneId.of("America/New_York");
    static final Duration STEP = Duration.ofMinutes(5);
    static final int HORIZON = 30;
    // Two times the one-way cost used by the development replay.
    static final double COST = 10;
    record Candle(Instant at, double open, double high, double low, double close, long volume) {
        boolean valid() {
            return at != null && at.getEpochSecond()%300 == 0 && at.getNano()==0 && volume>0
                    && low>0 && Double.isFinite(high) && low<=Math.min(open,close) && high>=Math.max(open,close);
        }
    }
    record Book(Instant at, Instant close, List<String> ranked, Map<String,Signal> signals, Fit fit) {
        Book {
            ranked = List.copyOf(ranked);
            signals = Map.copyOf(signals);
        }
        boolean current(Instant now, Instant expectedClose) {
            return close.equals(expectedClose) && !now.isBefore(at) && now.isBefore(at.plusSeconds(60))
                    && now.isBefore(close);
        }
        Optional<CapitalRotation.Forecast> forecast(String symbol) {
            var signal = signals.get(symbol);
            return signal == null ? Optional.empty() : fit.estimate(signal,HORIZON,COST).map(Estimate::forecast);
        }
    }
    private record Path(double move, double efficiency) {}
    private static Path path(Map<Instant,Candle> series, Instant at) {
        var start = at.minusSeconds(1800);
        var first = series.get(start);
        if (first == null) return null;
        double distance=0, prev=first.open;
        for (int i=0;i<6;i++) {
            var b = series.get(start.plusSeconds(i*300L));
            if (b==null) return null;
            distance+=Math.abs(b.close-prev);
            prev=b.close;
        }
        double move=prev/first.open-1;
        if (!Double.isFinite(distance) || Math.abs(move)>=1) return null;
        return new Path(move,distance==0?0:Math.min(1,Math.abs(prev-first.open)/distance));
    }
    static Map<Instant,Candle> index(List<Candle> bars, Instant until) {
        var out = new HashMap<Instant,Candle>();
        for (var b : bars) {
            if (b==null || b.at==null) throw new IllegalArgumentException("Missing bar");
            if (b.at.plus(STEP).isAfter(until)) continue;
            if (!b.valid() || out.putIfAbsent(b.at,b)!=null) throw new IllegalArgumentException("Ambiguous bar");
        }
        return out;
    }
    private static Map<String,Signal> signals(Map<String,Map<Instant,Candle>> data, Instant at, Instant close) {
        var a=path(data.get("SPY"),at);
        var b=path(data.get("QQQ"),at);
        if (a==null || b==null) return Map.of();
        double bench=(a.move+b.move)/2;
        var result = new TreeMap<String,Signal>();
        for (var item : data.entrySet()) {
            var p=path(item.getValue(),at);
            if (p==null || Math.abs(p.move-bench)>=1) continue;
            result.put(item.getKey(),new Signal(Feed.IEX,item.getKey(),at,close,p.move,p.move-bench,p.efficiency));
        }
        return result;
    }
    static Fit train(LocalDate day, Map<LocalDate,Instant> closes, Map<String,Map<Instant,Candle>> data) {
        var labels = new ArrayList<Label>();
        for (var d : new TreeSet<>(closes.keySet())) {
            if (!d.isBefore(day) || d.isBefore(day.minusDays(90))) continue;
            var close=closes.get(d);
            for (var t=d.atTime(10,0).atZone(ET).toInstant(); !t.plusSeconds(2400).isAfter(close);t=t.plus(STEP)) {
                for (var s : signals(data,t,close).values()) {
                    var tape=data.get(s.symbol());
                    Instant start=t.plus(STEP), end=start.plusSeconds(60L*HORIZON);
                    boolean complete=true;
                    for (var i=start;!i.isAfter(end);i=i.plus(STEP)) {
                        if (!tape.containsKey(i)) { complete=false; break; }
                    }
                    if (!complete) continue;
                    double y=(tape.get(end).open/tape.get(start).open-1)*10000;
                    if (Math.abs(y)<10000) labels.add(new Label(s,HORIZON,s.through(HORIZON),y));
                }
            }
        }
        return new Fit(day,labels);
    }
    static boolean positive(Signal s) { return s.momentum()>0 && s.excess()>0; }
    static Optional<Book> build(Instant at, Instant close, Map<String,Map<Instant,Candle>> data,
                                Set<String> names, Fit fit) {
        if (names.isEmpty() || at.atZone(ET).getHour()<10 || !at.isBefore(close)) return Optional.empty();
        var map=signals(data,at,close);
        if (!map.keySet().containsAll(names)) return Optional.empty();
        var ranked=names.stream().sorted(Comparator.<String,Boolean>comparing(s -> !positive(map.get(s)))
                .thenComparingDouble(s -> -map.get(s).excess()*map.get(s).efficiency())
                .thenComparing(Comparator.naturalOrder())).toList();
        return Optional.of(new Book(at,close,ranked,map,fit));
    }
}
