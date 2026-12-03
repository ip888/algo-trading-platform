package com.trading.analysis;

import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Correlation Calculator - Analyzes correlation between positions.
 * 
 * Features:
 * - Calculate pairwise correlation between symbols
 * - Build correlation matrix
 * - Identify highly correlated positions
 * - Suggest diversification improvements
 * - Track correlation over time
 * 
 * Goal: Reduce portfolio concentration risk and improve diversification.
 */
public class CorrelationCalculator {
    private static final Logger logger = LoggerFactory.getLogger(CorrelationCalculator.class);
    
    private final BrokerClient client;
    private static final int CORRELATION_PERIOD = 20; // 20 days for correlation
    private static final double HIGH_CORRELATION_THRESHOLD = 0.7; // 70% correlation
    
    public CorrelationCalculator(BrokerClient client) {
        this.client = client;
        logger.info("CorrelationCalculator initialized");
    }
    
    /**
     * Correlation result record
     */
    public record CorrelationResult(
        String symbol1,
        String symbol2,
        double correlation,
        boolean isHighlyCorrelated
    ) {}
    
    /**
     * Portfolio correlation analysis
     */
    public record PortfolioCorrelation(
        Map<String, Map<String, Double>> correlationMatrix,
        List<CorrelationResult> highCorrelations,
        double averageCorrelation,
        double diversificationScore  // 0.0 (highly correlated) to 1.0 (well diversified)
    ) {}
    
    // Coverage floor only; ten observations do not establish statistical confidence.
    private static final int MIN_COMMON_RETURNS = 10;
    private static final double MIN_OVERLAP = 0.8;
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    private record ReturnInterval(LocalDate from, LocalDate to) {}

    /** Unknown exposure must reach the entry gate, never disappear from its matrix. */
    public PortfolioCorrelation analyzePortfolio(List<String> symbols) {
        if (symbols == null) throw unavailable("Symbol coverage missing");
        List<String> unique = new ArrayList<>();
        for (String symbol : symbols) {
            if (symbol == null || symbol.isBlank()) throw unavailable("Invalid symbol");
            String normalized = symbol.trim().toUpperCase(Locale.ROOT);
            if (!unique.contains(normalized)) unique.add(normalized);
        }
        if (unique.size() < 2) {
            return new PortfolioCorrelation(Map.of(), List.of(), 0.0, 1.0);
        }
        Map<String, Map<ReturnInterval, Double>> returns = new LinkedHashMap<>();
        for (String symbol : unique) returns.put(symbol, calculateReturns(symbol));
        Map<String, Map<String, Double>> matrix = new LinkedHashMap<>();
        List<CorrelationResult> high = new ArrayList<>();
        double total = 0;
        int count = 0;
        for (String symbol : unique) {
            matrix.put(symbol, new LinkedHashMap<>());
            matrix.get(symbol).put(symbol, 1.0);
        }
        for (int i = 0; i < unique.size(); i++) {
            for (int j = i + 1; j < unique.size(); j++) {
                String first = unique.get(i), second = unique.get(j);
                double correlation = calculateCorrelation(returns.get(first), returns.get(second));
                matrix.get(first).put(second, correlation);
                matrix.get(second).put(first, correlation);
                if (Math.abs(correlation) >= HIGH_CORRELATION_THRESHOLD) {
                    high.add(new CorrelationResult(first, second, correlation, true));
                }
                total += Math.abs(correlation);
                count++;
            }
        }
        double average = total / count;
        return new PortfolioCorrelation(matrix, List.copyOf(high), average, 1.0 - average);
    }

    /** Pair exact NY session intervals, not differently dated returns at the same index. */
    private Map<ReturnInterval, Double> calculateReturns(String symbol) {
        final List<Bar> bars;
        try {
            bars = client.getMarketHistory(symbol, CORRELATION_PERIOD + 1);
        } catch (Exception error) {
            throw new IllegalStateException("Correlation history unavailable for " + symbol, error);
        }
        if (bars == null) throw unavailable("Correlation history missing for " + symbol);
        NavigableMap<LocalDate, Double> closes = new TreeMap<>();
        for (Bar bar : bars) {
            if (bar == null || bar.timestamp() == null || !Double.isFinite(bar.close()) || bar.close() <= 0) {
                throw unavailable("Invalid correlation bar for " + symbol);
            }
            LocalDate day = bar.timestamp().atZone(NEW_YORK).toLocalDate();
            if (closes.putIfAbsent(day, bar.close()) != null) {
                throw unavailable("Duplicate correlation session for " + symbol);
            }
        }
        if (closes.size() <= MIN_COMMON_RETURNS) {
            throw unavailable("Insufficient correlation history for " + symbol);
        }
        while (closes.size() > CORRELATION_PERIOD + 1) closes.pollFirstEntry();
        Map<ReturnInterval, Double> result = new LinkedHashMap<>();
        Map.Entry<LocalDate, Double> previous = null;
        for (var current : closes.entrySet()) {
            if (previous != null) {
                double value = current.getValue() / previous.getValue() - 1.0;
                if (!Double.isFinite(value)) throw unavailable("Invalid correlation return for " + symbol);
                result.put(new ReturnInterval(previous.getKey(), current.getKey()), value);
            }
            previous = current;
        }
        return result;
    }

    private double calculateCorrelation(Map<ReturnInterval, Double> first, Map<ReturnInterval, Double> second) {
        List<Double> left = new ArrayList<>(), right = new ArrayList<>();
        for (var entry : first.entrySet()) {
            Double paired = second.get(entry.getKey());
            if (paired != null) {
                left.add(entry.getValue());
                right.add(paired);
            }
        }
        int n = left.size();
        if (n < MIN_COMMON_RETURNS || n < Math.ceil(MIN_OVERLAP * Math.max(first.size(), second.size()))) {
            throw unavailable("Insufficient aligned correlation coverage");
        }
        double meanLeft = left.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
        double meanRight = right.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
        double covariance = 0, varianceLeft = 0, varianceRight = 0;
        for (int i = 0; i < n; i++) {
            double x = left.get(i) - meanLeft, y = right.get(i) - meanRight;
            covariance += x * y;
            varianceLeft += x * x;
            varianceRight += y * y;
        }
        if (varianceLeft <= 0 || varianceRight <= 0) {
            throw unavailable("Zero-variance correlation is unknown");
        }
        double value = covariance / (Math.sqrt(varianceLeft) * Math.sqrt(varianceRight));
        if (!Double.isFinite(value) || Math.abs(value) > 1.0 + 1e-9) {
            throw unavailable("Non-finite correlation is unknown");
        }
        return Math.max(-1.0, Math.min(1.0, value));
    }

    private static IllegalStateException unavailable(String reason) {
        return new IllegalStateException(reason);
    }

    /** Unknown propagates, rather than falsely declaring that the pair is uncorrelated. */
    public boolean areHighlyCorrelated(String symbol1, String symbol2) {
        double correlation = calculateCorrelation(calculateReturns(symbol1), calculateReturns(symbol2));
        return Math.abs(correlation) >= HIGH_CORRELATION_THRESHOLD;
    }

    /**
     * Get diversification suggestions based on current portfolio.
     */
    public List<String> getDiversificationSuggestions(List<String> currentSymbols) {
        PortfolioCorrelation analysis = analyzePortfolio(currentSymbols);
        
        List<String> suggestions = new ArrayList<>();
        
        if (analysis.diversificationScore() < 0.5) {
            suggestions.add("Portfolio is highly correlated (score: " + 
                String.format("%.2f", analysis.diversificationScore()) + ")");
            suggestions.add("Consider reducing positions in correlated symbols");
        }
        
        if (!analysis.highCorrelations().isEmpty()) {
            suggestions.add("High correlations detected:");
            for (var pair : analysis.highCorrelations()) {
                suggestions.add(String.format("  %s ↔ %s (%.2f)", 
                    pair.symbol1(), pair.symbol2(), pair.correlation()));
            }
        }
        
        if (analysis.diversificationScore() > 0.7) {
            suggestions.add("Portfolio is well diversified (score: " + 
                String.format("%.2f", analysis.diversificationScore()) + ")");
        }
        
        return suggestions;
    }
}
