package com.trading.strategy;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.persistence.TradeDatabase.TradeRow;

import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/** Closed-fill attribution. Extra friction is an explicit scenario over realized fills. */
public final class ExpectedValueEngine {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final Pattern MODE = Pattern.compile("(?:^|[|\\s])regime=([A-Z_]+)(?=\\s|\\||$)");
    private static final Set<String> E2 = Set.of("E2_MEAN_REVERSION","E2_MOMENTUM","E2_TREND","E2_ORB");
    // Opening bracket from the immutable reason. The current DB stop can be a trailing amendment.
    private static final Pattern LEVELS = Pattern.compile(
            "(?:^|\\s)sl=([0-9]{1,9}[.,][0-9]{2})\\s+tp=([0-9]{1,9}[.,][0-9]{2})(?=\\s|$)");
    private final Map<String,Stats> brackets;
    private final Map<String,Stats> groups;
    private ExpectedValueEngine(Map<String,Stats> groups,Map<String,Stats> brackets) {
        this.groups = Map.copyOf(groups);
        this.brackets = Map.copyOf(brackets);
    }

    /** Bucket each distance to the nearest ten basis points to absorb penny rounding. */
    private static String bracket(String family, double price, double stop, double target) {
        if (!(0<stop && stop<price && price<target && Double.isFinite(target))) return null;
        long sl=Math.round((1-stop/price)*1000), tp=Math.round((target/price-1)*1000);
        if (sl==0 || tp==0 || tp>1000) return null;
        return family+" SL"+(10*sl)+" TP"+(10*tp);
    }

    private static String family(String raw) {
        String tag = raw.strip().toUpperCase(Locale.ROOT).split(" +\\(",2)[0];
        if (E2.contains(tag)) return tag;
        return switch (tag) {
            case "SCALP", "ORB", "MOMENTUM", "RSI DIP BUY" -> tag;
            case "MEAN REVERSION", "MEAN_REVERSION" -> "MEAN_REVERSION";
            case "MACD TREND", "MACD" -> "MACD";
            case "MTF DIRECT BUY", "MULTI-TIMEFRAME", "MTF TREND ENTRY", "MTF" -> "MTF";
            default -> "UNKNOWN";
        };
    }

    public static String key(String source, MarketRegime mode) {
        String[] parts = Objects.toString(source,"").split("/",2);
        String tag = family(parts[0]);
        if (E2.contains(tag) && parts.length==2) tag += "/"+family(parts[1]);
        return tag+"@"+(mode==null ? "UNKNOWN" : mode.name());
    }

    static String group(TradeRow t) {
        String reason = Objects.toString(t.entryReason(),"");
        var parts = reason.split("\\|",-1);
        String source = "SCALP".equals(t.strategy()) ? "SCALP" : parts.length>1 ? parts[1] : "";
        var match = MODE.matcher(reason);
        MarketRegime mode = null;
        String stored = t.entryRegime();
        if (stored==null || stored.isBlank() || stored.equals("UNKNOWN"))
            stored = match.find() ? match.group(1) : null;
        if (stored!=null) {
            try { mode = MarketRegime.valueOf(stored); }
            catch (IllegalArgumentException ignored) { /* Unrecognized legacy regime. */ }
        }
        return key(source,mode);
    }

    private static class Stats {
        int rows, n, wins, losses;
        double pnl, grossBps, positive, negative, costScale;
        final Set<LocalDate> sessions = new HashSet<>();
        void record(TradeRow t) {
            rows++;
            double principal = t.entryPrice()*t.quantity();
            if (!(t.entryPrice()>0 && t.quantity()>0 && Double.isFinite(principal) && principal>0
                    && t.exitPrice()>0 && Double.isFinite(t.exitPrice()) && t.entryTime()!=null
                    && !t.entryTime().isAfter(t.exitTime()) && Double.isFinite(t.pnl()))) return;
            double bps = t.pnl()/principal*10000;
            double scale = .5*(1+t.exitPrice()/t.entryPrice());
            if (!Double.isFinite(bps) || !Double.isFinite(scale)) return;
            n++;
            sessions.add(t.exitTime().atZone(ET).toLocalDate());
            pnl += t.pnl();
            grossBps += bps;
            costScale += scale;
            if (bps>0) { wins++; positive+=bps; }
            if (bps<0) { losses++; negative+=bps; }
        }
        double net(double extraBps) { return (grossBps-extraBps*costScale)/n; }
        boolean supported() { return n>=20 && sessions.size()>=10; }
    }

    public static ExpectedValueEngine before(Collection<TradeRow> history, Instant exclusive) {
        Map<String,Stats> groups = new TreeMap<>();
        Map<String,Stats> brackets = new TreeMap<>();
        for (var t:history) if (t.exitTime()!=null && t.exitTime().isBefore(exclusive)) {
            String family=group(t);
            groups.computeIfAbsent(family, k->new Stats()).record(t);
            var match=LEVELS.matcher(Objects.toString(t.entryReason(),""));
            if (!family.contains("UNKNOWN") && match.find()) {
                String key=bracket(family,t.entryPrice(),Double.parseDouble(match.group(1).replace(',','.')),
                        Double.parseDouble(match.group(2).replace(',','.')));
                if (key!=null) brackets.computeIfAbsent(key,k->new Stats()).record(t);
            }
        }
        return new ExpectedValueEngine(groups,brackets);
    }

    public record Estimate(String group, int trades, int sessions, boolean supported,
                           double netBps, double dollars) {}

    public Optional<Estimate> estimate(String source, MarketRegime mode, double notional, double extraBps) {
        String group = key(source,mode);
        return estimate(group,groups.get(group),notional,extraBps);
    }

    public Optional<Estimate> matched(String source,MarketRegime mode,double price,double stop,double target,
                                      double shares,double extraBps) {
        String k=bracket(key(source,mode),price,stop,target);
        if (k==null || !(shares>0 && Double.isFinite(shares))) return Optional.empty();
        return estimate(k,brackets.get(k),price*shares,extraBps);
    }

    private static Optional<Estimate> estimate(String group,Stats s,double notional,double extraBps) {
        if (group.contains("UNKNOWN") || s==null || s.n==0 || !(notional>0 && Double.isFinite(notional)
                && extraBps>=0 && extraBps<10000)) return Optional.empty();
        double net = s.net(extraBps);
        double usd = net/10000*notional;
        if (!Double.isFinite(usd)) return Optional.empty();
        return Optional.of(new Estimate(group,s.n,s.sessions.size(),s.supported(),net,usd));
    }

    public Map<String,Map<String,Object>> report() {
        Map<String,Map<String,Object>> table = new TreeMap<>();
        groups.forEach((key,s)->{
            var row = new LinkedHashMap<String,Object>();
            row.put("trades",s.n);
            row.put("excluded",s.rows-s.n);
            row.put("sessions",s.sessions.size());
            row.put("wins",s.wins);
            row.put("losses",s.losses);
            row.put("attributed",!key.contains("UNKNOWN"));
            row.put("fillPnlUsd",s.pnl);
            if (s.n>0) {
                row.put("meanFillBps",s.net(0));
                row.put("meanAfter10Bps",s.net(10));
                row.put("meanAfter20Bps",s.net(20));
                if (s.wins>0) row.put("meanWinBps",s.positive/s.wins);
                if (s.losses>0) row.put("meanLossBps",s.negative/s.losses);
            }
            var byBracket=new TreeMap<String,Object>();
            brackets.forEach((name,sample)->{
                if (name.startsWith(key+" ") && sample.n>0)
                    byBracket.put(name.substring(key.length()+1),Map.of("trades",sample.n,
                            "fillPnlUsd",sample.pnl,"meanAfter10Bps",sample.net(10),"meanAfter20Bps",sample.net(20)));
            });
            if (!byBracket.isEmpty()) row.put("openingBracketBps",byBracket);
            table.put(key,row);
        });
        return table;
    }
}
