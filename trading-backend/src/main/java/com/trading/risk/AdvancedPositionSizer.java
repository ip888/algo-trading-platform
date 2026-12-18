package com.trading.risk;

import com.trading.config.Config;
import com.trading.persistence.TradeDatabase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;

/**
 * Advanced position sizing using Kelly Criterion, volatility adjustment,
 * and correlation-based limits for optimal capital allocation.
 * 
 * Key Features:
 * - Kelly Criterion for optimal bet sizing
 * - Volatility-based adjustments
 * - Win rate tracking per symbol
 * - Correlation-based position limits
 * - Maximum position size caps
 */
public class AdvancedPositionSizer {
    private static final Logger logger = LoggerFactory.getLogger(AdvancedPositionSizer.class);
    
    private final Config config;
    private final TradeDatabase database;
    private com.trading.autonomous.AdaptiveParameterManager adaptiveManager;
    
    // Track win rates per symbol for Kelly Criterion
    private final Map<String, SymbolStats> symbolStats = new HashMap<>();
    
    public AdvancedPositionSizer(Config config, TradeDatabase database) {
        this.config = config;
        this.database = database;
        
        logger.info("AdvancedPositionSizer initialized with Kelly Criterion");
    }
    
    /**
     * Set adaptive parameter manager for autonomous tuning.
     */
    public void setAdaptiveManager(com.trading.autonomous.AdaptiveParameterManager manager) {
        this.adaptiveManager = manager;
        logger.info("AdvancedPositionSizer now using adaptive parameter tuning");
    }
    
    /**
     * Calculate deployable capital (respecting reserve).
     * Feature #16: Smart Capital Reserve
     */
    private double calculateDeployableCapital(double totalEquity) {
        double reservePercent = config.getSmartCapitalReservePercent();
        double deployable = CapitalAllocation.deployableEquity(totalEquity, reservePercent);
        logger.debug("Capital: Total=${}, Reserve={}%, Deployable=${}", 
            String.format("%.2f", totalEquity), 
            String.format("%.0f", reservePercent * 100), 
            String.format("%.2f", deployable));
        return deployable;
    }
    
    /**
     * Calculate optimal position size using advanced methods.
     * Now respects capital reserve (Feature #16).
     */
    public double calculatePositionSize(String symbol, double equity, double currentPrice,
                                       double volatility, double stopLossPercent) {
        return calculatePositionSize(symbol, equity, currentPrice, volatility, stopLossPercent, null);
    }

    /**
     * Regime-aware overload: uses rolling Kelly stats conditioned on the current market regime
     * so win-rate assumptions reflect how THIS symbol has actually performed in conditions
     * like the current one, not a lifetime average that mixes bull and bear results.
     */
    public double calculatePositionSize(String symbol, double equity, double currentPrice,
                                       double volatility, double stopLossPercent, String regime) {

        // Calculate deployable capital (respecting reserve)
        double deployableEquity = calculateDeployableCapital(equity);
        if (deployableEquity <= 0.0 || !Double.isFinite(currentPrice)
                || currentPrice <= 0.0) return 0.0;
        
        // Calculate base size using selected method (with deployable capital)
        double baseSize = switch (config.getPositionSizingMethod()) {
            case "KELLY" -> {
                // Only Kelly consumes historical statistics. In FIXED/VOLATILITY,
                // avoid unnecessary database queries on the entry path.
                SymbolStats stats = symbolStats.computeIfAbsent(symbol,
                    k -> new SymbolStats(config.getPositionSizingDefaultWinRate()));
                updateStatsFromDatabase(symbol, stats, regime);
                yield calculateKellySize(deployableEquity, currentPrice, stats, stopLossPercent);
            }
            case "VOLATILITY" -> calculateVolatilitySize(deployableEquity, currentPrice, volatility);
            case "FIXED" -> calculateFixedSize(deployableEquity, currentPrice);
            default -> calculateFixedSize(deployableEquity, currentPrice);
        };
        
        // Apply volatility adjustment
        double volatilityAdjusted = applyVolatilityAdjustment(baseSize, volatility);
        
        // Configured ceiling is hard; the minimum is an eligibility threshold,
        // and can never increase a request after a risk or volatility reduction.
        double maxPercent = effectiveMaxPositionPercent();
        double finalSize = CapitalAllocation.boundedShares(volatilityAdjusted,
            deployableEquity, currentPrice, maxPercent, config.getPositionSizingMinPercent());
        
        logger.debug("{}: Position sizing - Base: {}, Vol-Adj: {}, Max%: {}%, Final: {} shares",
            symbol, String.format("%.2f", baseSize),
            String.format("%.2f", volatilityAdjusted),
            String.format("%.0f", maxPercent * 100),
            String.format("%.2f", finalSize));
        
        return finalSize;
    }

    private double effectiveMaxPositionPercent() {
        double configuredMax = config.getPositionSizingMaxPercent();
        double adaptiveMax = adaptiveManager != null && config.isPositionSizingAutoTuningEnabled()
            ? adaptiveManager.getAdaptiveMaxPositionPercent() : configuredMax;
        return CapitalAllocation.boundedFraction(configuredMax, adaptiveMax);
    }
    
    /**
     * Calculate position size using Kelly Criterion
     * Kelly % = (Win Rate * Avg Win - Loss Rate * Avg Loss) / Avg Win
     */
    private double calculateKellySize(double equity, double currentPrice, 
                                     SymbolStats stats, double stopLossPercent) {
        
        double winRate = stats.winRate;
        double lossRate = 1.0 - winRate;
        
        // Estimate average win/loss based on stop loss and typical R:R
        double avgLoss = stopLossPercent;
        double avgWin = stopLossPercent * config.getPositionSizingKellyRiskReward();
        if (!CapitalAllocation.validFraction(winRate)
                || !Double.isFinite(avgLoss) || !Double.isFinite(avgWin)
                || avgLoss <= 0.0 || avgWin <= 0.0) return 0.0;
        
        // Kelly formula
        double kellyPercent = (winRate * avgWin - lossRate * avgLoss) / avgWin;
        
        // Apply Kelly fraction (use adaptive if available, otherwise config)
        double configuredFraction = config.getPositionSizingKellyFraction();
        double adaptiveFraction = adaptiveManager != null && config.isPositionSizingAutoTuningEnabled()
            ? adaptiveManager.getAdaptiveKellyFraction() : configuredFraction;
        double kellyFraction = CapitalAllocation.boundedFraction(configuredFraction, adaptiveFraction);
        
        kellyPercent *= kellyFraction;
        
        // A non-positive Kelly fraction is not a trade. Do not impose a floor
        // that turns an unfavorable estimate into a positive order quantity.
        kellyPercent = Math.max(0.0, Math.min(kellyPercent, 0.25));
        
        // Calculate position size
        double positionValue = equity * kellyPercent;
        double shares = positionValue / currentPrice;
        
        logger.debug("Kelly sizing: WinRate={}%, Kelly%={}%, Fraction={}, Shares={}",
            String.format("%.1f", winRate * 100), String.format("%.1f", kellyPercent * 100), String.format("%.2f", kellyFraction), String.format("%.2f", shares));
        
        return shares;
    }
    
    /**
     * Calculate position size based on volatility
     * Higher volatility = smaller position
     */
    private double calculateVolatilitySize(double equity, double currentPrice, double volatility) {
        if (!Double.isFinite(volatility) || volatility < 0.0
                || !CapitalAllocation.validFraction(config.getPositionSizingVolatilityRiskPercent())) {
            return 0.0;
        }
        // Target risk per trade
        double targetRisk = equity * config.getPositionSizingVolatilityRiskPercent();

        // Adjust for volatility (higher vol = smaller position)
        double volatilityMultiplier = 1.0 / (1.0 + volatility * 10);

        double positionValue = targetRisk * volatilityMultiplier;
        return positionValue / currentPrice;
    }

    /**
     * ATR-aware sizing: shares = (equity × risk%) / (entry − stop).
     * Total $-risk is capped regardless of underlying volatility — high-vol names
     * get smaller share counts because their ATR-derived stops sit further away.
     *
     * Returns 0 if {@code stopPrice} is invalid (>= entry); caller should fall back
     * to the conventional sizing path or skip the trade.
     *
     * Result is still capped by max-position-percent. If that cap or the stop-risk
     * target is below min-position-percent, skip instead of raising the risk budget.
     */
    public double calculateAtrPositionSize(String symbol, double equity,
                                           double currentPrice, double stopPrice) {
        double deployable = calculateDeployableCapital(equity);
        double riskPct = config.getAtrSizingRiskPercent();
        if (!CapitalAllocation.validFraction(riskPct)) return 0.0;
        double raw = RiskManager.calculateVolTargetedSize(deployable, currentPrice, stopPrice, riskPct);
        double sized = CapitalAllocation.boundedShares(raw, deployable, currentPrice,
            effectiveMaxPositionPercent(), config.getPositionSizingMinPercent());

        logger.debug("{}: ATR sizing - risk={}%, entry={}, stop={}, raw={}, capped={} shares",
            symbol,
            String.format("%.2f", riskPct * 100),
            String.format("%.2f", currentPrice),
            String.format("%.2f", stopPrice),
            String.format("%.2f", raw),
            String.format("%.2f", sized));

        return sized;
    }
    
    /**
     * Calculate fixed percentage position size
     */
    private double calculateFixedSize(double equity, double currentPrice) {
        if (!CapitalAllocation.validFraction(config.getPositionSizingFixedPercent())) return 0.0;
        double positionValue = equity * config.getPositionSizingFixedPercent();
        return positionValue / currentPrice;
    }
    
    /**
     * Apply volatility adjustment to position size
     */
    private double applyVolatilityAdjustment(double baseSize, double volatility) {
        if (!config.isPositionSizingVolatilityAdjustEnabled()) {
            return baseSize;
        }
        if (!Double.isFinite(volatility) || volatility < 0.0
                || !Double.isFinite(config.getPositionSizingVolatilityMultiplier())
                || config.getPositionSizingVolatilityMultiplier() < 0.0) return 0.0;
        
        // Reduce size for high volatility
        // volatility of 0.02 (2%) = 0.8x multiplier
        // volatility of 0.05 (5%) = 0.5x multiplier
        double multiplier = 1.0 / (1.0 + volatility * config.getPositionSizingVolatilityMultiplier());
        
        return baseSize * multiplier;
    }
    
    /**
     * Update symbol statistics from database.
     * When {@code regime} is non-null, prefers a rolling 20-trade regime-conditioned
     * sample over the lifetime average — closer to how this symbol will actually behave
     * in the current market environment.
     */
    private void updateStatsFromDatabase(String symbol, SymbolStats stats, String regime) {
        try {
            // Try regime-conditioned rolling stats first (20-trade window)
            if (regime != null && !regime.isBlank()) {
                var rolling = database.getRollingSymbolStatistics(symbol, regime, 20);
                if (rolling != null && rolling.totalTrades() >= 3) {
                    stats.winRate = rolling.winRate();
                    stats.totalTrades = rolling.totalTrades();
                    stats.avgWin = rolling.avgWin() > 0 ? rolling.avgWin() : stats.avgWin;
                    stats.avgLoss = rolling.avgLoss() > 0 ? rolling.avgLoss() : stats.avgLoss;
                    logger.debug("{}: Kelly stats from rolling {}-trade {} sample — WinRate: {}%",
                        symbol, rolling.totalTrades(), regime,
                        String.format("%.1f", stats.winRate * 100));
                    return;
                }
            }
            // Fall back to lifetime stats when regime sample is too small
            var dbStats = database.getSymbolStatistics(symbol);
            if (dbStats != null && dbStats.totalTrades() > 0) {
                stats.winRate = dbStats.winRate();
                stats.totalTrades = dbStats.totalTrades();
                stats.avgWin = dbStats.avgWin();
                stats.avgLoss = dbStats.avgLoss();
                logger.debug("{}: Kelly stats from lifetime DB — WinRate: {}%, Trades: {}",
                    symbol, String.format("%.1f", stats.winRate * 100), stats.totalTrades);
            }
        } catch (Exception e) {
            logger.debug("Could not load stats for {}: {}", symbol, e.getMessage());
        }
    }
    
    /**
     * Record trade result to update win rate
     */
    public void recordTradeResult(String symbol, boolean isWin, double pnl) {
        SymbolStats stats = symbolStats.computeIfAbsent(symbol, 
            k -> new SymbolStats(config.getPositionSizingDefaultWinRate()));
        
        stats.totalTrades++;
        
        if (isWin) {
            stats.wins++;
            stats.totalWinAmount += pnl;
        } else {
            stats.totalLossAmount += Math.abs(pnl);
        }
        
        // Update win rate
        stats.winRate = (double) stats.wins / stats.totalTrades;
        
        // Update average win/loss
        if (stats.wins > 0) {
            stats.avgWin = stats.totalWinAmount / stats.wins;
        }
        int losses = stats.totalTrades - stats.wins;
        if (losses > 0) {
            stats.avgLoss = stats.totalLossAmount / losses;
        }
        
        logger.info("{}: Trade recorded - WinRate: {}% ({}/{}), Avg Win: ${}, Avg Loss: ${}",
            symbol, String.format("%.1f", stats.winRate * 100), stats.wins, stats.totalTrades,
            String.format("%.2f", stats.avgWin), String.format("%.2f", stats.avgLoss));
    }
    
    /**
     * Get current win rate for a symbol
     */
    public double getWinRate(String symbol) {
        SymbolStats stats = symbolStats.get(symbol);
        return stats != null ? stats.winRate : config.getPositionSizingDefaultWinRate();
    }
    
    /**
     * Check if position size should be reduced due to correlation
     */
    public boolean shouldReduceForCorrelation(String symbol, Map<String, Double> currentPositions) {
        if (!config.isPositionSizingCorrelationLimitEnabled()) {
            return false;
        }
        
        // Count positions in same sector/category
        // For now, simple implementation - could be enhanced with actual correlation data
        int correlatedPositions = 0;
        
        // Check if we have too many positions (simple correlation proxy)
        if (currentPositions.size() >= config.getPositionSizingMaxCorrelatedPositions()) {
            logger.warn("{}: Max correlated positions reached ({}), reducing size", 
                symbol, currentPositions.size());
            return true;
        }
        
        return false;
    }
    
    /**
     * Statistics for a symbol
     */
    private static class SymbolStats {
        double winRate;
        int totalTrades;
        int wins;
        double avgWin;
        double avgLoss;
        double totalWinAmount;
        double totalLossAmount;
        
        SymbolStats(double defaultWinRate) {
            this.winRate = defaultWinRate;
            this.totalTrades = 0;
            this.wins = 0;
            this.avgWin = 0.0;
            this.avgLoss = 0.0;
            this.totalWinAmount = 0.0;
            this.totalLossAmount = 0.0;
        }
    }
}

