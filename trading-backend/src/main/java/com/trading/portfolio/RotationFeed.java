package com.trading.portfolio;

import com.trading.api.AlpacaClient;
import java.time.*;
import java.util.*;
import java.util.function.*;
import static com.trading.portfolio.RotationMarket.*;

/** No account reads or order operations. A slow history load never blocks the profile. */
final class RotationFeed {
    private final AlpacaClient data;
    private final Supplier<Set<String>> targets;
    private final Function<Instant,Optional<Instant>> calendar;
    private final Consumer<String> report;
    private LocalDate date;
    private Set<String> trained = Set.of();
    private RotationCalibration.Fit fit;
    private volatile Book published;

    RotationFeed(AlpacaClient data, Supplier<Set<String>> targets, Function<Instant,Optional<Instant>> calendar,
                 Consumer<String> report) {
        this.data=data;
        this.targets=targets;
        this.calendar=calendar;
        this.report=report;
    }
    Book read(Instant now, Instant close, Set<String> universe) {
        var b=published;
        return b!=null && b.close().equals(close) && !now.isBefore(b.at()) && now.isBefore(b.at().plus(STEP))
                && now.isBefore(close) && universe.equals(Set.copyOf(b.ranked())) ? b : null;
    }
    private Map<LocalDate,Instant> sessions(LocalDate day) throws Exception {
        var json=data.priorSessions(day);
        if (json==null || !json.isArray() || json.isEmpty() || json.size()>90) throw new IllegalArgumentException();
        var result=new TreeMap<LocalDate,Instant>();
        for (var row:json) {
            var d=LocalDate.parse(row.path("date").asText());
            var close=LocalTime.parse(row.path("close").asText());
            if (d.getDayOfWeek().getValue()>5 || !d.isBefore(day) || d.isBefore(day.minusDays(90))
                    || !LocalTime.of(9,30).equals(LocalTime.parse(row.path("open").asText()))
                    || !(close.equals(LocalTime.of(13,0)) || close.equals(LocalTime.of(16,0)))
                    || result.put(d,d.atTime(close).atZone(ET).toInstant())!=null) throw new IllegalArgumentException();
        }
        return result;
    }
    private Map<String,Map<Instant,Candle>> get(Set<String> universe, int count, Instant cutoff) throws Exception {
        var all=new TreeSet<>(universe);
        all.add("SPY"); all.add("QQQ");
        var bars=new TreeMap<String,Map<Instant,Candle>>();
        for (var symbol:all) {
            Thread.sleep(350);
            if (count<100 && !Instant.now().isBefore(cutoff.plusSeconds(55))) throw new IllegalStateException();
            var raw=data.getBars(symbol,"5Min",count);
            bars.put(symbol,index(raw.stream().map(b -> new Candle(b.timestamp(),b.open(),b.high(),
                    b.low(),b.close(),b.volume())).toList(),cutoff));
        }
        return bars;
    }
    Thread start() {
        return Thread.ofVirtual().name("abc-pricing").start(()->{
            Instant next=Instant.MIN;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(1000);
                    var now=Instant.now();
                    var close=calendar.apply(now);
                    if (close.isEmpty() || now.isBefore(next)) continue;
                    var names=Set.copyOf(targets.get());
                    if (names.isEmpty() || names.size()>32 || names.stream().anyMatch(n -> !n.matches("[A-Z]{1,8}"))) continue;
                    var d=now.atZone(ET).toLocalDate();
                    var at=Instant.ofEpochSecond(Math.floorDiv(now.getEpochSecond(),300)*300);
                    if (!d.equals(date) || !trained.equals(names)) {
                        published=null;
                        next=now.plusSeconds(300);
                        var calendarDays=sessions(d);
                        var history=get(names,5000,d.atStartOfDay(ET).toInstant());
                        fit=train(d,calendarDays,history);
                        date=d; trained=names;
                        next=Instant.MIN;
                        continue;
                    }
                    if (at.atZone(ET).getHour()<10 || now.isBefore(at.plusSeconds(4))) continue;
                    next=at.plus(STEP);
                    if (!now.isBefore(at.plusSeconds(45))) continue;
                    var candidate=build(at,close.get(),get(names,10,at),names,fit);
                    published=candidate.orElse(null);
                    if (published==null) report.accept("incomplete");
                    else {
                        var book=published;
                        report.accept("ranked="+book.ranked().size()+" calibrated="+
                                names.stream().filter(n -> book.forecast(n).isPresent()).count());
                    }
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } catch (Exception unavailable) {
                    published=null;
                    next=Instant.now().plusSeconds(300);
                    report.accept("unavailable");
                }
            }
        });
    }
}
