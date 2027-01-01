package com.trading.portfolio;

import com.trading.api.model.Bar;
import com.trading.api.model.LiveBarQuality;
import java.time.*;
import java.util.*;

/** Read-only scan inputs. Never consulted for held exits, account checks or order prices. */
record SessionBars(Map<String,List<Bar>> minutes, Map<String,List<Bar>> five,
                   Set<String> repaired, int failedReads) {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    @FunctionalInterface interface Source {
        Map<String,List<Bar>> load(Collection<String> symbols, String frame, Instant start, Instant through);
    }
    SessionBars {
        minutes = Map.copyOf(minutes);
        five = Map.copyOf(five);
        repaired = Set.copyOf(repaired);
    }
    static final SessionBars EMPTY = new SessionBars(Map.of(),Map.of(),Set.of(),0);

    static SessionBars read(Collection<String> targets, Collection<String> held, Instant cut, Source source) {
        Instant open = cut.atZone(ET).toLocalDate().atTime(9,30).atZone(ET).toInstant();
        if (!cut.isAfter(open) || cut.isAfter(open.plusSeconds(390*60L))) return EMPTY;
        Set<String> requested = new LinkedHashSet<>(targets);
        requested.removeAll(held);
        if (requested.isEmpty() || requested.size()>63) return EMPTY;
        var edge = cut.minusSeconds(Math.floorMod(cut.getEpochSecond(),300));
        boolean slot = edge.isAfter(open) && cut.isBefore(edge.plusSeconds(120));
        Map<String,List<Bar>> minutes = new HashMap<>(), five = new HashMap<>();
        Set<String> repaired = new HashSet<>(), incomplete = new LinkedHashSet<>();
        int failures = 0;
        if (slot) {
            var group = new LinkedHashSet<>(requested);
            group.add("SPY");
            try {
                five.putAll(source.load(group,"5Min",open,edge));
                int expected = Math.toIntExact(Duration.between(open,edge).getSeconds()/300);
                for (String s : group)
                    if (five.getOrDefault(s,List.of()).size()<expected) incomplete.add(s);
            } catch (RuntimeException unavailable) { failures++; }
        }
        if (Thread.currentThread().isInterrupted()) return EMPTY;
        // Only sparse names need a full minute history. The other symbols use a six-minute tail.
        if (!incomplete.isEmpty() && incomplete.size()<=24) {
            try {
                var detail = source.load(incomplete,"1Min",open,cut);
                minutes.putAll(detail);
                for (var s : incomplete) {
                    var recovered = repair(open,edge,five.getOrDefault(s,List.of()),detail.getOrDefault(s,List.of()));
                    if (!recovered.isEmpty()) {
                        five.put(s,recovered);
                        repaired.add(s);
                    }
                }
            } catch (RuntimeException unavailable) { failures++; }
        }
        requested.removeAll(minutes.keySet());
        if (!requested.isEmpty() && !Thread.currentThread().isInterrupted()) {
            Instant tail = cut.minusSeconds(360);
            try { minutes.putAll(source.load(requested,"1Min",tail.isBefore(open)?open:tail,cut)); }
            catch (RuntimeException unavailable) { failures++; }
        }
        return new SessionBars(minutes,five,repaired,failures);
    }

    /** The transport has validated ordering and the requested window. Recheck
     * interval boundaries and reject duplicates. Never interpolate a missing minute. */
    static List<Bar> repair(Instant open, Instant edge, List<Bar> nativeBars, List<Bar> minutes) {
        if (!edge.isAfter(open) || edge.isAfter(open.plusSeconds(390*60L))
                || edge.getEpochSecond()%300!=0 || open.getEpochSecond()%300!=0
                || edge.getNano()!=0 || open.getNano()!=0) return List.of();
        Map<Instant,Bar> byFive = index(nativeBars,open,edge,300);
        Map<Instant,Bar> byMinute = index(minutes,open,edge.plusSeconds(60),60);
        if (byFive==null || byMinute==null) return List.of();
        List<Bar> out = new ArrayList<>();
        for (Instant start=open; start.isBefore(edge); start=start.plusSeconds(300)) {
            if (byFive.containsKey(start)) { out.add(byFive.get(start)); continue; }
            double high=0, low=Double.POSITIVE_INFINITY;
            long volume=0;
            for (int i=0;i<5;i++) {
                var b = byMinute.get(start.plusSeconds(60L*i));
                if (b==null || Long.MAX_VALUE-volume < b.volume()) return List.of();
                high=Math.max(high,b.high());
                low=Math.min(low,b.low());
                volume+=b.volume();
            }
            out.add(new Bar(start,byMinute.get(start).open(),high,low,
                    byMinute.get(start.plusSeconds(240)).close(),volume));
        }
        return List.copyOf(out);
    }

    private static Map<Instant,Bar> index(List<Bar> rows, Instant open, Instant end, int seconds) {
        var result = new HashMap<Instant,Bar>();
        Instant previous = null;
        for (Bar b : rows) {
            if (b==null || b.timestamp()==null) return null;
            var at = b.timestamp();
            if (at.isBefore(open) || !at.isBefore(end) || at.getNano()!=0 || at.getEpochSecond()%seconds!=0
                    || (previous!=null && !at.isAfter(previous))
                    || !(b.low()>0 && b.low()<=Math.min(b.open(),b.close())
                    && Math.max(b.open(),b.close())<=b.high() && Double.isFinite(b.high()) && b.volume()>0))
                return null;
            previous=at;
            result.put(at,b);
        }
        return result;
    }

    /** Only a recent, completed minute can rank a symbol as affordable. */
    Map<String,Bar> prices(Instant cut, Instant now) {
        Map<String,Bar> prices = new HashMap<>();
        minutes.forEach((symbol,rows) -> {
            if (rows.isEmpty()) return;
            var bar = rows.getLast();
            if (!bar.timestamp().plusSeconds(60).isAfter(cut)
                    && LiveBarQuality.completedMinute(List.of(bar),now)!=null)
                prices.put(symbol,bar);
        });
        return prices;
    }
}
