package com.trading.strategy;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.exits.AdaptiveExitEngine.Policy;
import com.trading.strategy.RankedUniverse.Pick;

/** Long ETF overlays after ordinary routing. Historical expectancy has no order authority. */
public final class EtfEconomics {
    private EtfEconomics() {}

    private static final java.util.Set<String> LONGS = java.util.Set.of(
            "SPY","QQQ","XLF","XLE","XLP","XOP","URA","OIH","GLD");
    public static boolean inUniverse(String symbol) { return symbol!=null && LONGS.contains(symbol); }

    public static double target(Assessment model, double entry, double approved) {
        return Math.min(approved,entry*(model.exit()==Policy.PROTECTED_SHORT ? 1.01 : 1.015));
    }

    /** Feasibility at the best planned exit, independent of historical sample size. */
    public static boolean targetCoversCosts(double reference, Double limit, double target, double bps) {
        double buy = limit==null ? reference : Math.max(reference,cents(limit));
        return buy>0 && Double.isFinite(buy) && Double.isFinite(target)
                && clearsCosts(10000*(cents(target)/buy-1),bps);
    }

    private static double cents(double value) {
        return Double.isFinite(value) ? java.math.BigDecimal.valueOf(value)
                .setScale(2,java.math.RoundingMode.HALF_UP).doubleValue() : Double.NaN;
    }

    public enum Band { QUIET, NORMAL, FAST }
    public record Assessment(Band band, boolean bearConfirmed, boolean bandConfirmed, Policy exit) {}

    public record Admission(Assessment model,String code) {}

    public static Admission admit(Pick pick,String symbol,MarketRegime regime,java.time.Instant now) {
        if (pick==null || !pick.current(symbol,regime,now) || !inUniverse(symbol)
                || regime==null || regime==MarketRegime.STRONG_BEAR || regime==MarketRegime.HIGH_VOLATILITY
                || !("UP".equals(pick.market()) || "RANGE".equals(pick.market()))
                || pick.best().isEmpty() || !(pick.rangeFraction()>0 && Double.isFinite(pick.rangeFraction())))
            return new Admission(null,"ETF24_STALE");
        Assessment a=assess(pick);
        if (!a.bearConfirmed()) return new Admission(null,"ETF24_BEAR_VETO");
        if (!a.bandConfirmed()) return new Admission(null,"ETF24_BAND_VETO");
        return new Admission(a,"ETF24_"+a.band());
    }

    /** Gross signed return needed to cover half the round-trip rate on each notional.
     * A price range or a bracket target is not a forecast of this return. */
    public static double minimumGrossBps(double roundTripBps) {
        if (!(roundTripBps >= 0 && roundTripBps < 10000))
            throw new IllegalArgumentException("Invalid round-trip basis points");
        return roundTripBps / (1 - roundTripBps / 20000);
    }

    public static boolean clearsCosts(double expectedGrossBps, double roundTripBps) {
        return Double.isFinite(expectedGrossBps) && expectedGrossBps > minimumGrossBps(roundTripBps);
    }

    /** Classify once at the signal close using the last six completed five-minute ranges. */
    public static Assessment assess(Pick p) {
        if (p == null || p.regime() == null || !(p.rangeFraction() > 0 && Double.isFinite(p.rangeFraction())))
            throw new IllegalArgumentException("Missing ETF evidence");
        var band = p.rangeFraction() < .0015 ? Band.QUIET :
                p.rangeFraction() < .004 ? Band.NORMAL : Band.FAST;
        boolean impulse = p.eligible("MOMENTUM") && (p.eligible("TREND") || p.eligible("ORB"));
        boolean up = "UP".equals(p.market());
        boolean bear = p.regime() != MarketRegime.WEAK_BEAR || (up && impulse);
        boolean quality = p.qualityConfirmed() && p.best().isPresent();
        boolean confirmed = switch (band) {
            case QUIET -> quality && (p.eligible("TREND") || impulse);
            case NORMAL -> quality;
            case FAST -> up && impulse;
        };
        var exit = switch (band) {
            case QUIET -> Policy.PROTECTED_SHORT;
            case NORMAL -> Policy.PROTECTED20;
            case FAST -> Policy.DELAYED20;
        };
        return new Assessment(band, bear, confirmed, exit);
    }
}
