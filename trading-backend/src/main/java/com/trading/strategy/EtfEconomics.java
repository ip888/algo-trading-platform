package com.trading.strategy;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.exits.AdaptiveExitEngine.Policy;
import com.trading.strategy.RankedUniverse.Pick;

/** Long ETF research and shadow diagnostics. Call after normal routing and admission checks. */
public final class EtfEconomics {
    private EtfEconomics() {}

    public enum Band { QUIET, NORMAL, FAST }
    public record Assessment(Band band, boolean bearConfirmed, boolean bandConfirmed, Policy exit) {}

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
