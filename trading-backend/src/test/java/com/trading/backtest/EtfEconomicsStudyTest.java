package com.trading.backtest;

import com.trading.config.Config;
import com.trading.exits.AdaptiveExitEngine.Policy;
import com.trading.risk.*;
import com.trading.strategy.EtfEconomics;
import com.trading.strategy.EtfEconomics.Assessment;
import com.trading.strategy.SmallAccountEngine;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static com.trading.backtest.JointBooks.*;
import static com.trading.backtest.SessionSimulator.*;
import static org.junit.jupiter.api.Assertions.*;

/** Fixed comparisons, with one independent shadow sample per capital and cost. */
@EnabledIfSystemProperty(named="etf.cycles",matches=".+")
class EtfEconomicsStudyTest {
    enum Arm { BASE, BEAR, ENTRY, EXIT, COMBINED, EXPECTANCY }
    record Key(int capital, int bps, Arm arm) {}
    record Group(String regime, EtfEconomics.Band band) {}
    static final class History {
        private final Set<LocalDate> dates = new HashSet<>();
        private int count;
        private double sum;
        void add(LocalDate date, double grossBps) {
            dates.add(date);
            sum += grossBps;
            count++;
        }
        boolean supported() { return count >= 20 && dates.size() >= 10; }
        boolean clears(int bps) { return supported() && EtfEconomics.clearsCosts(sum/count,bps); }
    }

    @Test void stress2020() throws Exception { compare(2020,6); }
    @Test void drawdown2022() throws Exception { compare(2022,6); }
    @Test void revisit2025() throws Exception { compare(2025,12); }
    @Test void revisit2026() throws Exception { compare(2026,3); }

    private void compare(int year, int months) throws Exception {
        var log=(ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("com.trading");
        var original=log.getLevel();
        try {
            log.setLevel(ch.qos.logback.classic.Level.ERROR);
            var data=EtfMinutes.read(Path.of(System.getProperty("etf.cycles")),
                    YearMonth.of(year-1,2),YearMonth.of(year,1).plusMonths(months));
            run(year,data);
        } finally { log.setLevel(original); }
    }

    private void run(int year, EtfMinutes data) throws Exception {
        var config=new Config();
        var flatten=LocalTime.parse(config.getEodExitTime());
        var cutoff=flatten.minusMinutes(config.getMainEodEntryCutoffMinutes());
        var scanner=new EtfSignalTape(data,config,cutoff);
        Map<Key,Book> books=new LinkedHashMap<>();
        Map<Key,Map<Group,History>> history=new HashMap<>();
        var coverage=new TreeMap<String,Integer>();
        for (var session:data.days.entrySet()) {
            var date=session.getKey();
            if (date.getYear()!=year) continue;
            var day=new TreeMap<>(session.getValue());
            day.keySet().retainAll(scanner.names);
            if (!day.containsKey("SPY")) continue;
            var tape=scanner.scan(day,k->coverage.merge(k,1,Integer::sum));
            for (int capital:CAPITALS) for (int bps:COSTS) {
                var sample=history.computeIfAbsent(new Key(capital,bps,Arm.COMBINED),k->new HashMap<>());
                Map<Candidate,Group> groups=new HashMap<>();
                var closed=new ArrayList<Trade>();
                for (var arm:Arm.values()) {
                    var book=books.computeIfAbsent(new Key(capital,bps,arm),k->new Book(capital));
                    var tier=CapitalTierManager.getParameters(book.cash);
                    double ceiling=WholeShareBudget.scanCeiling(config,book.cash,book.cash,book.cash);
                    var rules=new Rules(tier.maxPositions(),ceiling/book.cash,.01,.014,.015,bps,flatten);
                    var limits=new Controls(config.getSmartCapitalReservePercent(),tier.minPositionValue(),cutoff,
                            Duration.ofMillis(config.getPostLossCooldownMs()),Duration.ofMinutes(15));
                    var signals=new TreeMap<Instant,List<Candidate>>();
                    var exits=new HashMap<Candidate,Policy>();
                    for (var observation:tape.tape()) {
                        if (!observation.routed()) continue;
                        var p=observation.pick();
                        for (var setup:SmallAccountEngine.setups(p,p.regime(),p.end(),true,observation.route(),
                                p.reference(),ceiling,config.getEngineFrictionBps())) {
                            if (setup.entry()!=SmallAccountEngine.Entry.ROUTED) continue;
                            var c=new Candidate(p.symbol(),setup.family(),setup.score(),p.end());
                            var exit=Policy.PROTECTED20;
                            if (arm!=Arm.BASE) {
                                if (!(p.rangeFraction()>0)) continue;
                                Assessment a=EtfEconomics.assess(p);
                                var group=new Group(p.regime().name(),a.band());
                                if (arm!=Arm.EXIT && !a.bearConfirmed()) continue;
                                if (arm!=Arm.BEAR && arm!=Arm.EXIT && !a.bandConfirmed()) continue;
                                if (arm==Arm.EXPECTANCY) {
                                    var stats=sample.get(group);
                                    if (stats==null || !stats.supported()) {
                                        book.counts.merge("SPARSE",1,Integer::sum);
                                        continue;
                                    }
                                    if (!stats.clears(bps)) {
                                        book.counts.merge("BELOW_COST",1,Integer::sum);
                                        continue;
                                    }
                                }
                                if (arm==Arm.COMBINED) groups.put(c,group);
                                if (arm==Arm.EXIT || arm==Arm.COMBINED || arm==Arm.EXPECTANCY) exit=a.exit();
                            }
                            signals.computeIfAbsent(p.end(),k->new ArrayList<>()).add(c);
                            exits.put(c,exit);
                        }
                    }
                    var result=replayWithExits(date,day,signals,book.cash,rules,exits::get,limits);
                    book.add(result,tape.modes());
                    assertEquals(book.cash-capital,book.gains-book.losses,.000001);
                    if (arm==Arm.COMBINED) closed.addAll(result.trades());
                }
                // No same-session learning. Observe all combined outcomes even when the
                // expectancy arm declined a trade, with no fee subtraction from gross returns.
                for (var t:closed) {
                    var group=Objects.requireNonNull(groups.get(t.signal()));
                    sample.computeIfAbsent(group,k->new History()).add(date,10000*(t.exit()/t.entry()-1));
                }
            }
        }
        System.out.println("ETF24_COVERAGE "+year+" "+coverage);
        assertEquals(Arm.values().length*CAPITALS.size()*COSTS.size(),books.size());
        var lines=new ArrayList<String>();
        books.forEach((k,b)->{
            assertTrue(b.daily.size() >= (year==2026 ? 55 : year==2025 ? 210 : 105));
            var baseline=books.get(new Key(k.capital(),k.bps(),Arm.BASE));
            var ci=interval(b.daily,baseline.daily);
            lines.add(String.format(Locale.ROOT,"%d,%d,%d,%s,%d,%d,%d,%d,%.4f,%.4f,%.4f,%d,%.4f,%.4f,%.4f,%.4f,%d,%d",
                    year,k.capital(),k.bps(),k.arm(),b.daily.size(),b.trades,b.active,b.wins,b.cash-k.capital(),
                    b.drawdown,b.costs,b.counts.getOrDefault("WEAK_BEAR",0),b.pnl.getOrDefault("WEAK_BEAR",0.0),
                    b.cash-baseline.cash,ci[0],ci[1],b.counts.getOrDefault("SPARSE",0),b.counts.getOrDefault("BELOW_COST",0)));
        });
        lines.forEach(line->System.out.println("ETF24_BOOK "+line));
        var saved=Path.of("research","etf24_results.csv");
        // Load regression evidence only after the final decision of the window.
        assertEquals(Files.readAllLines(saved).stream()
                .filter(line->line.startsWith(year+",")).toList(),lines);
    }
}
