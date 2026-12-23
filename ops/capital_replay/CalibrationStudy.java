package com.trading.portfolio;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static com.trading.portfolio.RotationCalibration.*;

/** Local-only, date-ordered evaluation of the actual Java estimator. No network or account access. */
public final class CalibrationStudy {
    private static final class Metrics {
        int tested, skipped, aboveCost;
        final Map<LocalDate,DoubleSummaryStatistics> errors = new TreeMap<>();
        final Map<LocalDate,DoubleSummaryStatistics> zeroErrors = new TreeMap<>();
        final Map<LocalDate,DoubleSummaryStatistics> residuals = new TreeMap<>();
        final Map<LocalDate,DoubleSummaryStatistics> net = new TreeMap<>();
        private void add(Label y, Optional<Estimate> model) {
            if (model.isEmpty()) { skipped++; return; }
            tested++;
            var f = model.get().forecast();
            var day = y.signal().day();
            double residual = y.grossBps() - f.forwardBps();
            residuals.computeIfAbsent(day,d->new DoubleSummaryStatistics()).accept(residual);
            errors.computeIfAbsent(day,d->new DoubleSummaryStatistics()).accept(Math.abs(residual));
            zeroErrors.computeIfAbsent(day,d->new DoubleSummaryStatistics()).accept(Math.abs(y.grossBps()));
            if (f.forwardBps() - f.uncertaintyBps() > 10) {
                aboveCost++;
                net.computeIfAbsent(day,d->new DoubleSummaryStatistics()).accept(y.grossBps()-10);
            }
        }
        private String avg(Map<LocalDate,DoubleSummaryStatistics> m) {
            return m.isEmpty() ? "null" : Double.toString(m.values().stream()
                    .mapToDouble(DoubleSummaryStatistics::getAverage).average().orElseThrow());
        }
        String json() {
            return "{\"tested\":"+tested+",\"insufficient\":"+skipped+",\"test_days\":"+errors.size()
                    +",\"mae_bps\":"+avg(errors)+",\"zero_mae_bps\":"+avg(zeroErrors)
                    +",\"mean_residual_bps\":"+avg(residuals)+",\"above_cost\":"+aboveCost
                    +",\"above_cost_days\":"+net.size()+",\"mean_net_above_cost_bps\":"+avg(net)+"}";
        }
    }

    static Label parse(String line) {
        var v = line.split("\\t",-1);
        if (v.length!=10) throw new IllegalArgumentException();
        var x = new Signal(Feed.valueOf(v[0]), v[1], Instant.parse(v[2]), Instant.parse(v[3]),
                Double.parseDouble(v[4]),Double.parseDouble(v[5]),Double.parseDouble(v[6]));
        return new Label(x,Integer.parseInt(v[7]),Instant.parse(v[8]),Double.parseDouble(v[9]));
    }

    public static void main(String[] args) throws IOException {
        var byDay = new TreeMap<LocalDate,List<Label>>();
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = input.readLine()) != null) {
            var label = parse(line);
            byDay.computeIfAbsent(label.signal().day(),d->new ArrayList<>()).add(label);
        }
        var history = new ArrayList<Label>();
        var results = new TreeMap<String,Metrics>();
        byDay.forEach((day, batch)-> {
            var fit = new Fit(day, history);
            for (var row : batch) {
                var prediction = fit.estimate(row.signal(),row.minutes(),5);
                var key = row.signal().feed().name()+"_"+row.minutes();
                results.computeIfAbsent(key,k->new Metrics()).add(row,prediction);
            }
            history.addAll(batch);
        });
        var out = new StringJoiner(",","{","}");
        results.forEach((key,value)->out.add("\""+key+"\":"+value.json()));
        System.out.println(out);
    }
}
