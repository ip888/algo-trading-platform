package com.trading.portfolio;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static com.trading.portfolio.RotationCalibration.*;
import static com.trading.portfolio.CapitalRotation.*;

/** Development-only integration exercise. Normalized fixtures do not represent positions or executions. */
public final class SelectorStudy {
    private static final Safety OK = new Safety(true,true,true,true,true,true,true,true,true);
    private static final Duration STEP = Duration.ofMinutes(5);
    private static final Funds CASH = new Funds(2000,600,5000,500,.10,1);
    private static final Funds FULL = new Funds(2000,0,5000,0,.10,0);

    private static Signal signal(String[] v, int offset, int i) {
        return new Signal(Feed.DEVELOPMENT,v[i],Instant.parse(v[offset]),Instant.parse(v[offset+1]),
                Double.parseDouble(v[i+1]),Double.parseDouble(v[i+2]),Double.parseDouble(v[i+3]));
    }

    private static Optional<Snapshot> snapshot(Fit fit, String[] v, int offset, Funds funds, int minutes) {
        var held = signal(v,offset,offset+2);
        var opened = held.day().atTime(9,30).atZone(ZoneId.of("America/New_York")).toInstant();
        var lot = new Lot(held,"synthetic",opened,10,100,5,true);
        var alternatives = new ArrayList<Alternative>();
        if (!v[offset+6].equals("-")) {
            alternatives.add(new Alternative(signal(v,offset,offset+6),100,15,1,5,5,5,true));
        }
        var frame = new Frame("development",held.at(),held.at(),held.close().minusSeconds(3600),
                held.close().minusSeconds(900),Duration.ofMinutes(minutes),OK,funds);
        return fit.snapshot(frame,lot,alternatives);
    }

    public static void main(String[] args) throws IOException {
        boolean byWindow = Arrays.equals(args,new String[]{"--by-window"});
        if (args.length != 0 && !byWindow) throw new IllegalArgumentException();
        var in = new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
        var labels = new ArrayList<Label>();
        String line;
        while ((line=in.readLine()) != null && !line.equals("--")) {
            var label = CalibrationStudy.parse(line);
            if (label.signal().feed() != Feed.DEVELOPMENT) throw new IllegalArgumentException();
            labels.add(label);
        }
        if (line == null) throw new IllegalArgumentException();
        var counts = new TreeMap<String,Integer>();
        var fits = new HashMap<LocalDate,Fit>();
        var windows = new TreeMap<Instant,String>();
        while ((line=in.readLine()) != null) {
            var v = line.split("\\t",-1);
            if (v.length != 20) throw new IllegalArgumentException();
            var earlier = signal(v,0,2);
            var current = signal(v,10,12);
            if (!earlier.at().plus(STEP).equals(current.at()) || !earlier.close().equals(current.close())
                    || !"SPY".equals(earlier.symbol()) || !"SPY".equals(current.symbol()))
                throw new IllegalArgumentException("Inconsistent window");
            String prior = windows.putIfAbsent(current.at(),line);
            if (prior != null && !prior.equals(line)) throw new IllegalArgumentException("Revised window");
        }
        var details = new StringJoiner(",","{","}");
        for (var entry : windows.entrySet()) {
            var v = entry.getValue().split("\\t",-1);
            var outcomes = new StringJoiner(",","[","]");
            var day = signal(v,10,12).day();
            var fit = fits.computeIfAbsent(day,d -> new Fit(d,labels));
            for (int h : List.of(15,30,60)) {
                for (var funds : List.of(CASH,FULL)) {
                    var previous = snapshot(fit,v,0,funds,h);
                    var current = snapshot(fit,v,10,funds,h);
                    String action = "INSUFFICIENT";
                    if (previous.isPresent() && current.isPresent()) {
                        var pair = new Pair(previous.get(),current.get());
                        action = select(List.of(pair),STEP).action().name();
                    }
                    var name = (funds.equals(CASH) ? "cash_" : "full_")+h+"_"+action;
                    counts.merge(name,1,Integer::sum);
                    if (byWindow) outcomes.add("\""+name+"\"");
                }
            }
            if (byWindow) details.add("\""+entry.getKey()+"\":"+outcomes);
        }
        if (byWindow) {
            System.out.println(details);
            return;
        }
        var out = new StringJoiner(",","{","}");
        counts.forEach((k,n) -> out.add("\""+k+"\":"+n));
        System.out.println(out);
    }
}
