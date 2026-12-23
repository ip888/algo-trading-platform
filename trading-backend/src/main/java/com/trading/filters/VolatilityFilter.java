package com.trading.filters;

import com.trading.analysis.MarketRegimeDetector.VolatilitySource;
import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import com.trading.api.model.LiveBarQuality;

import java.time.Clock;
import java.util.Optional;

/** Quote source for simple regime selection. Only a fresh index bar is an absolute VIX level. */
public final class VolatilityFilter {
    private final BrokerClient client;
    private final Clock clock;

    public VolatilityFilter(BrokerClient client) {
        this(client, Clock.systemUTC());
    }

    VolatilityFilter(BrokerClient client, Clock clock) {
        this.client = client;
        this.clock = clock;
    }

    public enum VolatilityState {
        NORMAL, HIGH, EXTREME, UNKNOWN
    }

    public record Observation(VolatilitySource source, double vix) {
        public boolean hasIndex() {
            return source == VolatilitySource.VIX && Double.isFinite(vix) && vix > 0;
        }
    }

    public Observation currentObservation() {
        Optional<Bar> index = fresh("VIX");
        if (index.isPresent()) return new Observation(VolatilitySource.VIX, index.get().close());
        // ETF prices and realized SPY volatility are not index points. Preserve a
        // fresh proxy's provenance without inventing an index or a trend.
        VolatilitySource source = fresh("VIXY").isPresent()
            ? VolatilitySource.VIXY_PROXY : VolatilitySource.UNAVAILABLE;
        return new Observation(source, Double.NaN);
    }

    private Optional<Bar> fresh(String symbol) {
        try {
            return client.getLatestBar(symbol)
                .filter(bar -> LiveBarQuality.assess(bar, clock.instant()) == LiveBarQuality.FRESH);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    public VolatilityState getVolatilityState() {
        var quote = currentObservation();
        if (!quote.hasIndex()) return VolatilityState.UNKNOWN;
        if (quote.vix() > 30.0) return VolatilityState.EXTREME;
        return quote.vix() > 20.0 ? VolatilityState.HIGH : VolatilityState.NORMAL;
    }

    /** Legacy diagnostic flag for a confirmed index below the entry halt threshold. */
    public boolean isVolatilityAcceptable() {
        var quote = currentObservation();
        return quote.hasIndex() && quote.vix() <= 25.0;
    }

    /** Returns NaN when no fresh index is available. Use currentObservation for decisions. */
    public double getCurrentVIX() {
        return currentObservation().vix();
    }
}
