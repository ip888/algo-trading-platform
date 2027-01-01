package com.trading.backtest;

import com.trading.api.model.Bar;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static com.trading.backtest.SessionSimulator.ET;

/** Read minute-start regular US observations. Missing five-minute windows never get a price. */
final class EtfMinutes {
    final Map<LocalDate,Map<String,List<Bar>>> days = new TreeMap<>();
    final Map<String,List<Bar>> minutes = new TreeMap<>();
    final Map<String,List<List<Bar>>> history = new TreeMap<>();
    final Map<String,Integer> rejected = new TreeMap<>();
    private static final Set<String> CLOCKS = Set.of("SPY","VIXY");

    static EtfMinutes read(Path dir) throws IOException {
        return read(dir,YearMonth.of(2023,11),YearMonth.of(2025,6));
    }
    static EtfMinutes read(Path dir,YearMonth first,YearMonth until) throws IOException {
        var data = new EtfMinutes();
        for (var month=first; month.isBefore(until); month=month.plusMonths(1)) {
            var raw = new TreeMap<LocalDate,Map<String,List<Bar>>>();
            try (var file=Files.newBufferedReader(dir.resolve(month+".csv"))) {
                String line;
                while ((line=file.readLine())!=null) {
                    var p = line.split(",");
                    if (p.length!=7) throw new IOException("Invalid ETF schema");
                    var t = Instant.ofEpochMilli(Long.parseLong(p[1]));
                    var date = t.atZone(ET).toLocalDate();
                    if (!YearMonth.from(date).equals(month)) throw new IOException("Wrong month");
                    var b = new Bar(t,Double.parseDouble(p[2]),Double.parseDouble(p[3]),
                            Double.parseDouble(p[4]),Double.parseDouble(p[5]),Math.round(Double.parseDouble(p[6])));
                    raw.computeIfAbsent(date,d->new TreeMap<>())
                            .computeIfAbsent(p[0],s->new ArrayList<>()).add(b);
                }
            }
            raw.forEach((date,day)->day.forEach((symbol,rows)->data.add(date,symbol,rows)));
        }
        return data;
    }

    void add(LocalDate d,String s,List<Bar> rows) {
        Instant start = d.atTime(9,30).atZone(ET).toInstant();
        var five = windows(start,rows);
        if (five.isEmpty()) rejected.merge(s,1,Integer::sum);
        else {
            days.computeIfAbsent(d,k->new TreeMap<>()).put(s,five);
            history.computeIfAbsent(s,k->new ArrayList<>()).add(five);
        }
        // A volatility proxy needs only previously observed minutes, even on sparse days.
        if (CLOCKS.contains(s)) {
            var clock = minutes.computeIfAbsent(s,k->new ArrayList<>());
            for (Bar b: rows) if (valid(b) && (clock.isEmpty() || b.timestamp().isAfter(clock.getLast().timestamp())))
                clock.add(b);
        }
    }

    private static boolean valid(Bar b) {
        return b.low()>0 && b.low()<=Math.min(b.open(),b.close()) && Double.isFinite(b.high())
                && Math.max(b.open(),b.close())<=b.high() && b.volume()>0 && b.volume()<Long.MAX_VALUE/390;
    }

    static List<Bar> windows(Instant open,List<Bar> rows) {
        var out = new ArrayList<Bar>();
        Instant last=null;
        for (var b:rows) {
            long offset = b.timestamp().getEpochSecond()-open.getEpochSecond();
            if (!valid(b) || offset<0 || offset>=23400 || offset%60!=0 || b.timestamp().getNano()!=0
                    || last!=null && !b.timestamp().isAfter(last)) return List.of();
            int i = (int)(offset/300);
            if (i>out.size()) return List.of();
            if (i==out.size()) out.add(new Bar(open.plusSeconds(i*300L),b.open(),b.high(),b.low(),b.close(),b.volume()));
            else {
                var a = out.getLast();
                out.set(i,new Bar(a.timestamp(),a.open(),Math.max(a.high(),b.high()),Math.min(a.low(),b.low()),
                        b.close(),a.volume()+b.volume()));
            }
            last=b.timestamp();
        }
        return out.size()==78 ? List.copyOf(out) : List.of();
    }

    HistoricalReplayBrokerClient broker() {
        var broker = new HistoricalReplayBrokerClient(Instant.EPOCH);
        broker.useFiveMinuteOpening(true);
        minutes.forEach((s,rows)->broker.loadBars(s,"1Min",rows));
        history.forEach((s,series)->{
            broker.loadBars(s,"5Min",HistoricalEngineAuditTest.aggregate(series,1));
            broker.loadBars(s,"15Min",HistoricalEngineAuditTest.aggregate(series,3));
            broker.loadBars(s,"1Hour",HistoricalEngineAuditTest.aggregate(series,12));
            broker.loadBars(s,"1Day",HistoricalEngineAuditTest.aggregate(series,78));
        });
        return broker;
    }
}
