package com.trading.backtest;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import com.trading.exits.AdaptiveExitEngine.Policy;
import java.time.*;
import java.util.*;
import static com.trading.backtest.SessionSimulator.*;
import static org.junit.jupiter.api.Assertions.*;

/** Freeze each baseline lot independently. Alternative lots can overlap. */
final class ExitComparison {
    private static final class Totals {
        int count, better, worse, greenToRed, losses, laterGreen;
        double net, delta, giveback, after30;
        int follow;
        final Map<Exit,Integer> reasons = new EnumMap<>(Exit.class);
        final Map<LocalDate,Double> days = new TreeMap<>();

        void add(LocalDate date, Trade t, Trade base, double peak, Double later) {
            double d = t.net()-base.net();
            count++;
            if (d>.005) better++;
            if (d<-.005) worse++;
            if (t.net()<0) {
                losses++;
                if (peak>0) greenToRed++;
            }
            if (later!=null) {
                follow++;
                after30 += later-t.net();
                if (t.net()<0 && later>0) laterGreen++;
            }
            giveback += Math.max(0,peak-t.net());
            net += t.net();
            delta += d;
            days.merge(date,d,Double::sum);
            reasons.merge(t.reason(),1,Integer::sum);
        }
        void print(String key) {
            System.out.printf(Locale.ROOT,"EXIT22 %s n=%d net=%.2f delta=%.2f better=%d worse=%d days=%d up=%d down=%d losers=%d greenToRed=%d giveback=%.2f follow=%d laterGreen=%d diff30=%.2f %s%n",
                    key,count,net,delta,better,worse,days.size(),
                    days.values().stream().filter(v->v>.005).count(),
                    days.values().stream().filter(v->v<-.005).count(),
                    losses,greenToRed,giveback,follow,laterGreen,after30,reasons);
        }
    }
    private final Map<String,Totals> matched = new TreeMap<>();
    private final Map<String,Double> portfolio = new TreeMap<>();
    void observe(LocalDate date, String split, Map<String,List<Bar>> day, Map<Instant,List<Candidate>> signals,
                 Result baseline, Rules rules, Map<Instant,MarketRegime> regimes, int capital) {
        String tag = capital+" "+(int)rules.roundTripBps()+" ";
        for (var p: Policy.values()) {
            String key = tag+p;
            double cash = portfolio.getOrDefault(key,(double)capital);
            var run = replay(date,day,signals,cash,rules,p);
            portfolio.put(key,run.cash());
            if (p==Policy.FIXED) assertEquals(baseline.cash(),run.cash(),.00001);
        }
        LocalTime cutoff = rules.flatten();
        for (int i=1; i<baseline.equity().size(); i++) {
            if (baseline.equity().get(i)<=baseline.equity().getFirst()*(1-rules.maxDayLoss())) {
                LocalTime halt = LocalTime.of(9,30).plusMinutes((i+1)*5L);
                if (halt.isBefore(cutoff)) cutoff = halt;
                break;
            }
        }
        double rate = rules.roundTripBps()/20000;
        for (var base : baseline.trades()) {
            Candidate c = base.signal();
            var bars = day.get(c.symbol());
            double seed = (base.shares()+.25)*base.entry()*(1+rate);
            var single = new Rules(1,1,rules.stop(),rules.target(),.99,rules.roundTripBps(),cutoff);
            for (var p : Policy.values()) {
                var result = replay(date,Map.of(c.symbol(),bars),Map.of(c.asOf(),List.of(c)),seed,single,p);
                assertEquals(1,result.trades().size());
                var t = result.trades().getFirst();
                assertEquals(base.shares(),t.shares());
                assertEquals(base.entry(),t.entry());
                if (p==Policy.FIXED) {
                    assertEquals(base.exitBar(),t.exitBar());
                    assertEquals(base.net(),t.net(),.00001);
                }
                double peak = Double.NEGATIVE_INFINITY;
                Double later = null;
                for (Bar b : bars) {
                    if (!b.timestamp().isBefore(c.asOf()) && b.timestamp().isBefore(t.exitBar()))
                        peak = Math.max(peak,net(t,b.close(),rate));
                    if (b.timestamp().equals(t.exitBar().plusSeconds(1800))
                            && !b.timestamp().atZone(ET).toLocalTime().isAfter(cutoff))
                        later = net(t,b.open(),rate);
                }
                String key = tag+p;
                matched.computeIfAbsent(key,k->new Totals()).add(date,t,base,peak,later);
                if (capital==10000 && rules.roundTripBps()==10) {
                    matched.computeIfAbsent(key+" "+split,k->new Totals()).add(date,t,base,peak,later);
                    if (p==Policy.FIXED || p==Policy.ADAPTIVE) {
                        matched.computeIfAbsent(key+" "+regimes.get(c.asOf())+" "+c.source(),k->new Totals())
                                .add(date,t,base,peak,later);
                        matched.computeIfAbsent(key+" "+t.reason(),k->new Totals()).add(date,t,base,peak,later);
                    }
                }
            }
        }
    }
    private static double net(Trade t, double price, double rate) {
        return (price*(1-rate)-t.entry()*(1+rate))*t.shares();
    }
    void report(String sample) {
        matched.forEach((key,v)->v.print(sample+" "+key));
        portfolio.forEach((key,cash)->System.out.printf(Locale.ROOT,"BOOK22 %s %s cash=%.2f%n",sample,key,cash));
    }
}
