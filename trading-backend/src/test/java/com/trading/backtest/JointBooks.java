package com.trading.backtest;

import com.trading.strategy.SmallAccountEngine.Entry;
import com.trading.exits.AdaptiveExitEngine.Policy;
import java.time.*;
import java.util.*;
import static com.trading.backtest.SessionSimulator.*;

final class JointBooks {
    enum Period { FIT, VALIDATE, TEST }
    record Pair(Entry entry, Policy exit) {
        public String toString() { return entry+"/"+exit; }
    }
    record Key(Period period, int capital, int bps, Pair pair) {}
    static final Pair BASE = new Pair(Entry.ROUTED,Policy.PROTECTED20);
    static final List<Integer> CAPITALS = List.of(500,1000);
    static final List<Integer> COSTS = List.of(10,20);
    static final class Book {
        double cash,peak,drawdown,gains,losses,costs;
        int trades,wins,active,cashRejects;
        final List<Double> daily = new ArrayList<>();
        final Map<String,Integer> counts = new TreeMap<>();
        final Map<String,Double> pnl = new TreeMap<>();
        Book(double cash) {this.cash=peak=cash;}
        void add(Result r,Map<Instant,String> modes) {
            daily.add(r.cash()-cash);
            cash=r.cash();
            cashRejects+=r.rejected().getOrDefault(Reject.CASH,0);
            if (!r.trades().isEmpty()) active++;
            for (double x:r.equity()) {
                peak=Math.max(peak,x);
                drawdown=Math.max(drawdown,peak-x);
            }
            for (var t:r.trades()) {
                trades++;
                costs+=t.costs();
                if (t.net()>0) {gains+=t.net();wins++;} else losses-=t.net();
                for (String k:List.of(modes.get(t.signal().asOf()),t.signal().symbol(),t.reason().name(),
                        t.signal().source())) {
                    counts.merge(k,1,Integer::sum);
                    pnl.merge(k,t.net(),Double::sum);
                }
            }
        }
        String summary(int initial) {
            return String.format(Locale.ROOT,"n=%d wins=%d active=%d days=%d net=%.4f dd=%.4f cost=%.4f cashRejects=%d ev=%s",
                    trades,wins,active,daily.size(),cash-initial,drawdown,costs,cashRejects,
                    trades==0 ? "NA" : String.format(Locale.ROOT,"%.4f",(cash-initial)/trades));
        }
    }
    final Map<Key,Book> books = new LinkedHashMap<>();
    Book book(Period p,int c,int b, Pair pair) {
        return books.computeIfAbsent(new Key(p,c,b,pair),x->new Book(c));
    }

    // Joint, deterministic selection. Equal weight per capital and cost scenario.
    // No validation or test results in ranking, and no switching to the runner-up.
    double fit(Pair pair) {
        double value=0;
        for (int c:CAPITALS) for(int b:COSTS) {
            var book = book(Period.FIT,c,b,pair);
            if (book.trades<20 || book.active<10) return Double.NEGATIVE_INFINITY;
            value+=(book.cash-c-.5*book.drawdown)/c;
        }
        return value/4;
    }
    Optional<Pair> select(List<Pair> pairs) {
        return pairs.stream().filter(p->Double.isFinite(fit(p)))
                .sorted(Comparator.<Pair>comparingDouble(this::fit).reversed().thenComparing(Pair::toString))
                .findFirst();
    }

    boolean passes(Period p, Pair pair) {
        for (int c:CAPITALS) for(int b:COSTS) {
            var trial=book(p,c,b,pair);
            var base=book(p,c,b,BASE);
            if (trial.trades<20 || trial.active<10 || trial.cash<=c || trial.cash<=base.cash
                    || trial.drawdown>c*.03) return false;
        }
        return true;
    }

    // Paired, circular five-session block bootstrap. Descriptive uncertainty only.
    static double[] interval(List<Double> outcome, List<Double> control) {
        int n=outcome.size();
        if (n==0 || control.size()!=n) throw new IllegalArgumentException("Unaligned books");
        double[] totals=new double[2000];
        var random=new Random(2301L);
        for (int j=0;j<totals.length;j++) {
            for (int i=0;i<n;i+=5) {
                int start=random.nextInt(n);
                for(int k=0;k<5 && i+k<n;k++) {
                    int at=(start+k)%n;
                    totals[j]+=outcome.get(at)-control.get(at);
                }
            }
        }
        Arrays.sort(totals);
        return new double[]{totals[49],totals[1949]};
    }
}
