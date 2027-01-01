package com.trading.strategy;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.exits.AdaptiveExitEngine;
import java.time.Instant;
import java.util.*;

/** Compare alternatives on completed observations. This class has no order authority. */
public final class SmallAccountEngine {
    public enum Entry { ROUTED, QUALITY, CONFIRMATION, RECOVERY }
    private SmallAccountEngine() {}

    public static final List<AdaptiveExitEngine.Policy> EXITS = List.of(
            AdaptiveExitEngine.Policy.PROTECTED20, AdaptiveExitEngine.Policy.DELAYED20,
            AdaptiveExitEngine.Policy.SHORT_TARGET, AdaptiveExitEngine.Policy.FLAT_HOUR,
            AdaptiveExitEngine.Policy.ADAPTIVE);

    public record Setup(Entry entry, String family, double score) {}

    /** ROUTED is the normal main-strategy BUY. Independent intraday setups
     * are only hypotheses for historical comparisons, never overrides. */
    public static List<Setup> setups(RankedUniverse.Pick p, MarketRegime mode, Instant now,
                                     boolean routed, String route, double price, double ceiling,
                                     double frictionBps) {
        if (p==null || mode==null || !p.current(p.symbol(),mode,now) || mode==MarketRegime.HIGH_VOLATILITY
                || mode==MarketRegime.STRONG_BEAR || !Set.of("UP","RANGE").contains(p.market())
                || !(price>0 && p.reference()>0 && Math.abs(price/p.reference()-1)<=.002)) return List.of();
        double score = p.capitalPriority(price,ceiling,frictionBps);
        if (!(score>0) || p.best().isEmpty()) return List.of();
        List<Setup> result = new ArrayList<>();
        if (routed) result.add(new Setup(Entry.ROUTED,route,score));
        if (!p.qualityConfirmed() || !(p.dollarVolume()>0 && p.rangeFraction()*10000>=frictionBps))
            return List.copyOf(result);
        if (routed) result.add(new Setup(Entry.QUALITY,route,score));
        var best = p.best().orElseThrow();
        result.add(new Setup(Entry.CONFIRMATION,best.source(),score));
        if (p.proposals().stream().anyMatch(x -> x.eligible() && "MEAN_REVERSION".equals(x.source())
                && x.score()>0 && x.score()<=1))
            result.add(new Setup(Entry.RECOVERY,"MEAN_REVERSION",score));
        return List.copyOf(result);
    }

    public record Payoff(double riskUsd, double rewardUsd, double breakEvenWinRate) {}

    /** Both legs carry half the additional friction. Stop gaps may exceed this modeled risk. */
    public static Optional<Payoff> payoff(double price, double stop, double target, double shares, double bps) {
        if (!(0<stop && stop<price && price<target && Double.isFinite(target) && shares>=1
                && shares==Math.rint(shares) && Double.isFinite(shares) && bps>=0 && bps<10000))
            return Optional.empty();
        double rate=bps/20000;
        double risk=shares*(price-stop+(price+stop)*rate);
        double reward=shares*(target-price-(price+target)*rate);
        if (!(reward>0 && risk>0 && Double.isFinite(risk+reward))) return Optional.empty();
        return Optional.of(new Payoff(risk,reward,risk/(risk+reward)));
    }
}
