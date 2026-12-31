package com.trading.strategy;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.List;

/** Stateless long-side signals. For inverse funds the price tests still run on the fund itself. */
public final class IntradayEngine {
    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final int OPENING = 6; // 09:30 through 09:55, inclusive
    private static final int SESSION = 78;
    private static final List<String> SOURCES = List.of("ORB", "MOMENTUM", "MEAN_REVERSION", "TREND");

    private IntradayEngine() {}

    public record Proposal(String source, double score, boolean eligible, String reason) {}

    /**
     * Inputs are start-stamped completed 5-minute bars, from the regular open up to the scan.
     * The caller enforces the exchange calendar, scan cutoff and freshness (including in replay).
     * Both series must cover exactly the same interval. Scores rank setups, not probabilities.
     */
    public static List<Proposal> evaluate(List<Bar> bars, List<Bar> spy, MarketRegime regime, boolean inverse) {
        if (regime == null) return blocked("UNKNOWN_REGIME");
        if (!valid(bars) || !valid(spy)) return blocked("INVALID_BARS");
        if (bars.size() != spy.size() || !bars.getLast().timestamp().equals(spy.getLast().timestamp())) {
            return blocked("MISALIGNED");
        }
        if (bars.size() <= OPENING) return blocked("WARMUP");
        if (regime == MarketRegime.HIGH_VOLATILITY || (!inverse && regime == MarketRegime.STRONG_BEAR)
                || (inverse && regime != MarketRegime.STRONG_BEAR && regime != MarketRegime.WEAK_BEAR)) {
            return blocked("DAILY_REGIME");
        }
        String tape = classify(spy);
        boolean allowed = inverse ? "DOWN".equals(tape) : "UP".equals(tape) || "RANGE".equals(tape);
        if (!allowed) {
            return blocked("SPY_REGIME");
        }

        int i = bars.size() - 1;
        Bar last = bars.get(i);
        Bar prev = bars.get(i - 1);
        double vwap = vwap(bars, i + 1);
        double priorVwap = vwap(bars, i);
        double volume = 0;
        for (int j = i - OPENING; j < i; j++) volume += bars.get(j).volume();
        double relativeVolume = last.volume() / (volume / OPENING);
        double close = last.close();
        double move = close / bars.get(i - 3).close() - 1;
        double stretch = close / vwap - 1;
        if (!Double.isFinite(move) || !Double.isFinite(stretch) || !Double.isFinite(priorVwap)) {
            return blocked("INVALID_BARS");
        }
        boolean rising = close > prev.close() && close > last.open();
        boolean above = stretch > 0 && stretch <= 0.025;

        // Only the first confirmed close through the fixed opening high, through 11:30 ET.
        double high = 0;
        for (int j = 0; j < OPENING; j++) high = Math.max(high, bars.get(j).high());
        double trigger = high * 1.002;
        boolean firstBreak = i < 24 && close > trigger;
        for (int j = OPENING; firstBreak && j < i; j++) firstBreak = bars.get(j).close() <= trigger;
        Proposal orb = signal("ORB", firstBreak && rising && above && relativeVolume >= 1.2,
                "OPENING_BREAK", (close / high - 1) / 0.006, relativeVolume / 2);

        // Fifteen-minute acceleration with participation versus the preceding half hour.
        Proposal momentum = signal("MOMENTUM", rising && above && move >= 0.003 && relativeVolume >= 1.3,
                "VOLUME_MOMENTUM", move / 0.01, relativeVolume / 2.5);

        // The pullback must predate the reversal. Avoid chasing price far beyond the mean.
        double dip = 1 - prev.close() / priorVwap;
        Proposal recovery = signal("MEAN_REVERSION", rising && dip >= 0.004 && dip <= 0.025
                        && close > prev.high() && stretch >= -0.003 && stretch <= 0.002,
                "VWAP_RECOVERY", dip / 0.012, (close / prev.close() - 1) / 0.01);

        // Continuation needs rising 15- and 30-minute averages, independent of volume spikes.
        double fast = sma(bars, i, 3);
        double slow = sma(bars, i, 6);
        double spread = fast / slow - 1;
        Proposal trend = signal("TREND", rising && above && close > fast && spread >= 0.001
                        && fast > sma(bars, i - 1, 3) && slow > sma(bars, i - 1, 6)
                        && bullishMacd(bars),
                "RISING_TREND", spread / 0.004, stretch / 0.01);
        return List.of(orb, momentum, recovery, trend);
    }

    /** Intraday SPY direction and short-term shock filter, independent of the daily regime. */
    public static String market(List<Bar> spy) {
        return valid(spy) && spy.size() >= OPENING ? classify(spy) : "UNKNOWN";
    }

    private static String classify(List<Bar> spy) {
        int n = spy.size();
        double close = spy.getLast().close();
        double mean = vwap(spy, n);
        double move = close / spy.get(n - 4).close() - 1;
        double high = 0;
        double low = Double.POSITIVE_INFINITY;
        for (int j = n - 3; j < n; j++) {
            high = Math.max(high, spy.get(j).high());
            low = Math.min(low, spy.get(j).low());
        }
        if (high / low >= 1.015 || Math.abs(move) >= 0.01) return "HIGH_VOLATILITY";
        if (close > mean && move >= 0.001) return "UP";
        if (close < mean && move <= -0.001) return "DOWN";
        return "RANGE";
    }

    private static boolean valid(List<Bar> bars) {
        if (bars == null || bars.isEmpty() || bars.size() > SESSION) return false;
        Bar first = bars.getFirst();
        if (first == null || first.timestamp() == null) return false;
        try {
            var open = first.timestamp().atZone(NY);
            if (open.getDayOfWeek().getValue() > 5 || open.getHour() != 9 || open.getMinute() != 30
                    || open.getSecond() != 0 || open.getNano() != 0) return false;
        } catch (DateTimeException ex) {
            return false;
        }
        int index = 0;
        for (Bar b : bars) {
            if (b == null || !first.timestamp().plusSeconds(300L * index++).equals(b.timestamp())
                    || b.volume() <= 0 || !Double.isFinite(b.high())
                    || !(b.low() > 0 && b.low() <= Math.min(b.open(), b.close())
                    && b.high() >= Math.max(b.open(), b.close()))) return false;
        }
        return true;
    }

    // Incremental volume weighting avoids overflow in cumulative price * volume and long sums.
    private static double vwap(List<Bar> bars, int endExclusive) {
        double total = 0;
        double mean = 0;
        for (int j = 0; j < endExclusive; j++) {
            Bar b = bars.get(j);
            double typical = b.low() + (b.high() - b.low()) / 3 + (b.close() - b.low()) / 3;
            total += b.volume();
            mean += (typical - mean) * (b.volume() / total);
        }
        return mean;
    }

    // Short-session MACD (3, 6, 3), seeded at the opening close. The sign tests are scale invariant.
    private static boolean bullishMacd(List<Bar> bars) {
        double fast = bars.getFirst().close();
        double slow = fast;
        double signal = 0;
        double macd = 0;
        for (Bar b : bars) {
            fast += (b.close() - fast) * 0.5;
            slow += (b.close() - slow) * (2.0 / 7);
            macd = fast - slow;
            signal += (macd - signal) * 0.5;
        }
        return macd > 0 && macd > signal;
    }

    private static double sma(List<Bar> bars, int end, int count) {
        double mean = 0;
        for (int j = 0; j < count; j++) mean += bars.get(end - j).close() / count;
        return mean;
    }

    private static Proposal signal(String source, boolean eligible, String reason, double strength, double confirmation) {
        if (!eligible || !Double.isFinite(strength) || !Double.isFinite(confirmation)) {
            return new Proposal(source, 0, false, "NO_SETUP");
        }
        double score = 0.60 + 0.25 * Math.clamp(strength, 0, 1) + 0.15 * Math.clamp(confirmation, 0, 1);
        return new Proposal(source, score, true, reason);
    }

    private static List<Proposal> blocked(String reason) {
        return SOURCES.stream().map(s -> new Proposal(s, 0, false, reason)).toList();
    }
}
