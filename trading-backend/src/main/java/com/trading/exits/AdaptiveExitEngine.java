package com.trading.exits;

/** Pure long-side policies. Fractions, not percentage points. No broker side effects. */
public final class AdaptiveExitEngine {
    private AdaptiveExitEngine() {}

    public enum Policy { FIXED, TIGHT_STOP, SHORT_TARGET, FLAT_HOUR, BREAK_EVEN, VIX12, VIX20, ADAPTIVE }

    /** A raised local floor may never be above the mark that triggered the change. */
    public static double bearishFloor(double previous, double entry, double mark) {
        if (!(mark > entry && entry > 0 && Double.isFinite(mark))) return previous;
        double preferred = entry * 1.001;
        return Math.max(previous, mark >= preferred + .01 ? preferred : entry);
    }

    public record Plan(Policy policy, double entry, double stop, double target,
                       double range, boolean closeNextOpen) {
        /** Call only on completed bars that survived both resting levels. */
        public Plan afterClose(double close, long minutes) {
            if (!(close > stop && close < target) || minutes < 0)
                throw new IllegalArgumentException("Invalid surviving bar");
            double move = close / entry - 1;
            boolean proxy = policy == Policy.VIX12 || policy == Policy.VIX20;
            boolean timed = (proxy || policy == Policy.FLAT_HOUR)
                    && ((minutes >= 60 && Math.abs(move) < .004) || (minutes >= 240 && move <= 0));
            double floor = stop;
            if ((proxy || policy == Policy.BREAK_EVEN) && close >= entry * 1.002)
                floor = Math.max(stop, entry);
            if (policy == Policy.ADAPTIVE) {
                // Delay trailing until the close clears ordinary five-minute noise.
                if (move >= Math.max(.004, 2 * range))
                    floor = Math.max(stop, Math.max(entry, close - entry * 1.5 * range));
                timed = (minutes >= (range >= .004 ? 45 : 90) && move <= 0)
                        || (minutes >= 180 && move < .002);
            }
            return new Plan(policy, entry, floor, target, range, timed);
        }
    }

    /** Mean high-low fraction of up to six completed bars BEFORE entry. */
    public static Plan open(Policy policy, double entry, double risk, double reward, double range) {
        if (policy == null || !(entry > 0 && Double.isFinite(entry) && risk > 0 && risk < 1
                && reward > 0 && Double.isFinite(reward) && range >= 0 && Double.isFinite(range)))
            throw new IllegalArgumentException("Invalid bracket");
        double noise = Math.clamp(range, .001, .006);
        switch (policy) {
            case TIGHT_STOP -> risk = Math.min(risk,.0075);
            case SHORT_TARGET -> reward = .01;
            case VIX12 -> { risk = .0078; reward = .009; }
            case VIX20 -> { risk = .01; reward = .015; }
            case ADAPTIVE -> {
                risk = Math.min(risk, Math.max(.006, 2.5 * noise));
                reward = Math.min(reward, Math.max(.008, 3.5 * noise));
            }
            default -> {}
        }
        return new Plan(policy, entry, entry*(1-risk), entry*(1+reward), noise, false);
    }
}
