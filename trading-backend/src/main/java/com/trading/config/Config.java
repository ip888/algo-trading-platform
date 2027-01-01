package com.trading.config;

import jakarta.validation.constraints.*;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

/**
 * Configuration manager for Alpaca API credentials and bot settings.
 * Loads from environment variables or config.properties file.
 */
public class Config {
    private static final Logger logger = LoggerFactory.getLogger(Config.class);
    private static final String CONFIG_FILE = "config.properties";
    private static final String DEFAULT_BASE_URL = "https://paper-api.alpaca.markets";
    
    @NotBlank(message = "API key is required")
    private final String apiKey;
    
    @NotBlank(message = "API secret is required")
    private final String apiSecret;
    
    @NotBlank(message = "Base URL is required")
    @Pattern(regexp = "^https://.*", message = "Base URL must use HTTPS")
    private final String baseUrl;
    
    private final Properties properties;

    public Config() {
        this.properties = loadProperties();
        this.baseUrl = loadBaseUrl();
        var credentials = loadCredentials();
        this.apiKey = credentials[0];
        this.apiSecret = credentials[1];
        
        // Validate configuration
        validate();
        
        if (isValid()) {
            logger.info("Configuration loaded successfully from {}", 
                apiKey != null && !apiKey.isEmpty() ? "environment/file" : "unknown");
        } else {
            logger.warn("Configuration incomplete - missing API credentials");
        }
    }
    
    private Properties loadProperties() {
        var props = new Properties();
        try (var fis = new FileInputStream(CONFIG_FILE)) {
            props.load(fis);
            logger.debug("Loaded properties from {}", CONFIG_FILE);
        } catch (IOException e) {
            logger.debug("No config.properties found");
        }
        return props;
    }

    private String[] loadCredentials() {
        // Try environment variables first
        var envKey = System.getenv("APCA_API_KEY_ID");
        var envSecret = System.getenv("APCA_API_SECRET_KEY");
        
        if (envKey != null && envSecret != null) {
            logger.debug("Loaded credentials from environment variables");
            return new String[]{envKey, envSecret};
        }

        // Fall back to properties file
        var key = properties.getProperty("APCA_API_KEY_ID");
        var secret = properties.getProperty("APCA_API_SECRET_KEY");
        
        if (key != null && secret != null) {
            logger.debug("Loaded credentials from {}", CONFIG_FILE);
            return new String[]{key, secret};
        }
        
        return new String[]{null, null};
    }

    private String loadBaseUrl() {
        return Optional.ofNullable(System.getenv("APCA_API_BASE_URL"))
                .or(() -> Optional.ofNullable(properties.getProperty("APCA_API_BASE_URL")))
                .orElse(DEFAULT_BASE_URL);
    }

    public String apiKey() {
        return apiKey;
    }

    public String apiSecret() {
        return apiSecret;
    }

    public String baseUrl() {
        return baseUrl;
    }
    
    public boolean isValid() {
        return apiKey != null && !apiKey.isEmpty() && 
               apiSecret != null && !apiSecret.isEmpty();
    }
    
    /**
     * Validate configuration using Bean Validation.
     * Throws IllegalStateException if validation fails.
     */
    public void validate() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        var violations = validator.validate(this);
        
        if (!violations.isEmpty()) {
            var errorMessages = violations.stream()
                .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                .toList();
            
            throw new IllegalStateException(
                "Configuration validation failed: " + String.join(", ", errorMessages)
            );
        }
    }
    
    // Notification settings
    public String getTelegramBotToken() {
        return getProperty("TELEGRAM_BOT_TOKEN");
    }
    
    public String getTelegramChatId() {
        return getProperty("TELEGRAM_CHAT_ID");
    }
    
    public String getEmailAddress() {
        return getProperty("EMAIL_ADDRESS");
    }
    
    public String getEmailPassword() {
        return getProperty("EMAIL_PASSWORD");
    }
    
    public String getEmailSmtpHost() {
        return getProperty("EMAIL_SMTP_HOST");
    }
    
    public String getEmailSmtpPort() {
        return getProperty("EMAIL_SMTP_PORT");
    }

    // ==================== Platform Configuration ====================
    
    /**
     * Check if Alpaca platform is enabled.
     * Default: true
     */
    public boolean isAlpacaEnabled() {
        return getBooleanProperty("ALPACA_ENABLED", true);
    }
    
    public String getTradingMode() {
        return getProperty("TRADING_MODE", "PAPER");
    }
    
    public boolean isLiveTradingMode() {
        return "LIVE".equalsIgnoreCase(getTradingMode());
    }
    
    private String getProperty(String key) {
        return Optional.ofNullable(System.getenv(key))
                .or(() -> Optional.ofNullable(properties.getProperty(key)))
                .orElse(null);
    }
    
    private String getProperty(String key, String defaultValue) {
        return Optional.ofNullable(System.getenv(key))
                .or(() -> Optional.ofNullable(properties.getProperty(key)))
                .orElse(defaultValue);
    }

    /**
     * Check if market hours bypass is enabled (for testing/development).
     */
    public boolean isMarketHoursBypassEnabled() {
        return getBooleanProperty("BYPASS_MARKET_HOURS", false);
    }
    
    /**
     * Check if test mode is enabled (simulates trades for demonstration).
     */
    public boolean isTestModeEnabled() {
        return getBooleanProperty("TEST_MODE", false);
    }
    
    /**
     * Get test mode frequency in seconds (how often to generate test trades).
     */
    public int getTestModeFrequency() {
        return getIntProperty("TEST_MODE_FREQUENCY", 60); // Default: every 60 seconds
    }
    
    /**
     * Get initial trading capital.
     */
    @Positive(message = "Initial capital must be positive")
    // No minimum: this is a fallback only. Live equity is fetched from Alpaca on startup.
    public double getInitialCapital() {
        return getDoubleProperty("INITIAL_CAPITAL", 1.0);
    }

    public boolean isPDTProtectionEnabled() {
        return getBooleanProperty("PDT_PROTECTION_ENABLED", true); // Default: enabled for safety
    }

    /**
     * Number of day-trade slots to reserve for protective exits before blocking new buys.
     * Default 2: allow buys at 0/3 and 1/3 used; block at 2/3 to keep 1 slot for stop-loss exit.
     * Old hardcoded value was 1 (blocked trading after just the first day trade — too aggressive).
     * Set PDT_RESERVE_THRESHOLD=3 to effectively disable the buy-block (not recommended).
     */
    public int getPdtReserveThreshold() {
        return getIntProperty("PDT_RESERVE_THRESHOLD", 2);
    }

    /**
     * Check if extended hours trading is enabled.
     * Allows trading during pre-market (4:00-9:30 AM) and post-market (4:00-8:00 PM).
     */
    public boolean isExtendedHoursEnabled() {
        return getBooleanProperty("EXTENDED_HOURS_ENABLED", false); // Default: disabled
    }
    
    private boolean getBooleanProperty(String key, boolean defaultValue) {
        String value = getProperty(key);
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(value);
    }
    
    private int getIntProperty(String key, int defaultValue) {
        String value = getProperty(key);
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            logger.warn("Invalid integer value for {}: {}", key, value);
            return defaultValue;
        }
    }


    public String getForcedMarketTrend() {
        return getProperty("FORCE_MARKET_TREND");
    }

    /**
     * Get bullish symbols for normal/low volatility trading.
     */
    public java.util.List<String> getBullishSymbols() {
        String symbols = getProperty("BULLISH_SYMBOLS", "SPY,QQQ,IWM");
        return java.util.Arrays.asList(symbols.split(","));
    }

    /**
     * Get bearish symbols for high volatility trading.
     */
    public java.util.List<String> getBearishSymbols() {
        String symbols = getProperty("BEARISH_SYMBOLS", "SH,PSQ,RWM");
        return java.util.Arrays.asList(symbols.split(","));
    }
    

    /**
     * Get VIX threshold for switching to bearish mode.
     */
    public double getVixThreshold() {
        return getDoubleProperty("VIX_THRESHOLD", 20.0);
    }

    /**
     * Get hysteresis value to prevent frequent mode switching.
     */
    public double getVixHysteresis() {
        return getDoubleProperty("VIX_HYSTERESIS", 2.0);
    }

    // ==================== Multi-Profile Configuration ====================
    
    public boolean isMultiProfileEnabled() {
        return getBooleanProperty("MULTI_PROFILE_ENABLED", false);
    }

    // Main Profile Settings    
    public double getMainProfileCapitalPercent() {
        // FIX: Convert integer percentage to decimal (60 → 0.60)
        return getIntProperty("MAIN_PROFILE_CAPITAL_PERCENT", 60) / 100.0;
    }

    public List<String> getMainBullishSymbols() {
        String symbols = getProperty("MAIN_BULLISH_SYMBOLS", "SPY,QQQ,IWM,DIA,XLF,XLE,XLK,XLV,XLI,XLP,XOP,XLU,URA,GRID");
        return java.util.Arrays.asList(symbols.split(","));
    }

    public List<String> getMainBearishSymbols() {
        String symbols = getProperty("MAIN_BEARISH_SYMBOLS", "SH,PSQ,RWM,DOG,SEF,ERY,REK,RXD,SIJ,SZK,DUG,SCO");
        return java.util.Arrays.asList(symbols.split(","));
    }

    public double getMainTakeProfitPercent() {
        return getDoubleProperty("MAIN_TAKE_PROFIT_PERCENT", 1.5);
    }

    public double getMainStopLossPercent() {
        return getDoubleProperty("MAIN_STOP_LOSS_PERCENT", 1.0);
    }

    public double getMainTrailingStopPercent() {
        return getDoubleProperty("MAIN_TRAILING_STOP_PERCENT", 1.2);
    }

    /**
     * Emergency stop-loss percent that bypasses hold-time restrictions.
     * If a position loses more than this %, sell immediately regardless of PDT hold time.
     * Default: 3.0%
     */
    public double getEmergencyStopLossPercent() {
        return getDoubleProperty("EMERGENCY_STOP_LOSS_PERCENT", 3.0);
    }

    // Experimental Profile Settings
    public double getExperimentalProfileCapitalPercent() {
        // FIX: Convert integer percentage to decimal (40 → 0.40)
        return getIntProperty("EXPERIMENTAL_PROFILE_CAPITAL_PERCENT", 40) / 100.0;
    }

    // ==================== Phase 1: Advanced Trading Strategies ====================
    
    /**
     * Minimum hold time in hours to prevent PDT violations.
     * Default: 16 hours (overnight hold)
     */
    public int getMinHoldTimeHours() {
        return getIntProperty("MIN_HOLD_TIME_HOURS", 16);
    }
    
    /**
     * Whether automated rebalancing is enabled.
     * Default: true
     */
    public boolean isAutoRebalancingEnabled() {
        return getBooleanProperty("ENABLE_AUTO_REBALANCING", true);
    }
    
    /**
     * Day of week for rebalancing (MONDAY, TUESDAY, etc.)
     * Default: MONDAY
     */
    public String getRebalancingDay() {
        return properties.getProperty("REBALANCING_DAY", "MONDAY");
    }
    
    /**
     * Hour of day for rebalancing (0-23)
     * Default: 4 (4 AM)
     */
    public int getRebalancingHour() {
        return getIntProperty("REBALANCING_HOUR", 4);
    }

    public List<String> getExperimentalBullishSymbols() {
        String symbols = getProperty("EXPERIMENTAL_BULLISH_SYMBOLS", "SPY,QQQ,IWM,DIA,XLF,XLE,XLK,XLV,GLD,SLV,TLT,XLU,XOP,URA,GRID");
        return java.util.Arrays.asList(symbols.split(","));
    }

    public List<String> getExperimentalBearishSymbols() {
        String symbols = getProperty("EXPERIMENTAL_BEARISH_SYMBOLS", "SH,PSQ,RWM,DOG,SEF,ERY,REK,RXD,GLL,ZSL,TBT,SDP,DUG,SCO");
        return java.util.Arrays.asList(symbols.split(","));
    }

    public double getExperimentalTakeProfitPercent() {
        return getDoubleProperty("EXPERIMENTAL_TAKE_PROFIT_PERCENT", 2.0);
    }

    public double getExperimentalStopLossPercent() {
        return getDoubleProperty("EXPERIMENTAL_STOP_LOSS_PERCENT", 1.0);
    }

    public double getExperimentalTrailingStopPercent() {
        return getDoubleProperty("EXPERIMENTAL_TRAILING_STOP_PERCENT", 1.0);
    }

    /** Round-trip cost floor for ETF entry feasibility, diagnostics and relative scan priority. */
    public double getEngineFrictionBps() {
        double bps = getDoubleProperty("ENGINE_FRICTION_BPS",10);
        return bps>=0 && bps<10000 ? bps : 10;
    }

    private double getDoubleProperty(String key, double defaultValue) {
        String value = getProperty(key);
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            logger.warn("Invalid double value for {}: {}", key, value);
            return defaultValue;
        }
    }
    
    private long getLongProperty(String key, long defaultValue) {
        String value = getProperty(key);
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            logger.warn("Invalid long value for {}: {}", key, value);
            return defaultValue;
        }
    }
    
    // Rate Limiting Settings
    public long getApiRequestDelayMs() {
        return Long.parseLong(getProperty("API_REQUEST_DELAY_MS", "300"));
    }
    
    public boolean isAdaptiveRateLimitEnabled() {
        return Boolean.parseBoolean(getProperty("ENABLE_ADAPTIVE_RATE_CONTROL", "true"));
    }
    
    public int getSymbolBatchSize() {
        return Integer.parseInt(getProperty("SYMBOL_BATCH_SIZE", "6"));
    }
    
    // ==================== FinGPT AI Integration ====================
    
    /**
     * Check if FinGPT AI integration is enabled.
     * Default: false (must be explicitly enabled)
     */
    public boolean isFinGPTEnabled() {
        return getBooleanProperty("FINGPT_ENABLED", false);
    }
    
    /**
     * Get HuggingFace API token for FinGPT models.
     */
    public String getHuggingFaceApiToken() {
        return getProperty("HUGGINGFACE_API_TOKEN");
    }
    
    /**
     * Get FinGPT sentiment model name.
     * Default: FinGPT/fingpt-sentiment_llama2-13b_lora
     */
    public String getFinGPTSentimentModel() {
        return getProperty("FINGPT_SENTIMENT_MODEL", "FinGPT/fingpt-sentiment_llama2-13b_lora");
    }
    
    /**
     * Get minimum confidence score for FinGPT sentiment to be considered valid.
     * Default: 0.3 (30% confidence)
     */
    public double getFinGPTMinConfidence() {
        return getDoubleProperty("FINGPT_MIN_CONFIDENCE", 0.3);
    }
    
    /**
     * Get FinGPT cache TTL in minutes.
     * Default: 15 minutes
     */
    public int getFinGPTCacheTTL() {
        return getIntProperty("FINGPT_CACHE_TTL_MINUTES", 15);
    }
    
    /**
     * Check if sentiment-based position scaling is enabled.
     * Default: true (when FinGPT is enabled)
     */
    public boolean isSentimentPositionScalingEnabled() {
        return getBooleanProperty("SENTIMENT_POSITION_SCALING", true);
    }
    
    /**
     * Get minimum position size multiplier based on sentiment.
     * Default: 0.5 (50% of base position for low confidence)
     */
    public double getSentimentMinMultiplier() {
        return getDoubleProperty("SENTIMENT_MIN_MULTIPLIER", 0.5);
    }
    
    /**
     * Get maximum position size multiplier based on sentiment.
     * Default: 1.5 (150% of base position for high confidence)
     */
    public double getSentimentMaxMultiplier() {
        return getDoubleProperty("SENTIMENT_MAX_MULTIPLIER", 1.5);
    }
    
    // ==================== Alpha Vantage Sentiment API ====================
    
    /**
     * Check if Alpha Vantage sentiment API is enabled.
     * Default: false (must be explicitly enabled)
     */
    public boolean isAlphaVantageEnabled() {
        return getBooleanProperty("ALPHA_VANTAGE_ENABLED", false);
    }
    
    /**
     * Get Alpha Vantage API key.
     */
    public String getAlphaVantageApiKey() {
        return getProperty("ALPHA_VANTAGE_API_KEY");
    }
    
    /**
     * Get number of news articles to fetch per symbol.
     * Default: 10
     */
    public int getAlphaVantageNewsLimit() {
        return getIntProperty("ALPHA_VANTAGE_NEWS_LIMIT", 10);
    }
    
    /**
     * Get Alpha Vantage cache TTL in minutes.
     * Default: 15 minutes
     */
    public int getAlphaVantageCacheTTL() {
        return getIntProperty("ALPHA_VANTAGE_CACHE_TTL_MINUTES", 15);
    }
    
    /**
     * Get minimum relevance score for news articles.
     * Articles below this threshold are filtered out.
     * Default: 0.3 (30% relevance)
     */
    public double getAlphaVantageMinRelevance() {
        return getDoubleProperty("ALPHA_VANTAGE_MIN_RELEVANCE", 0.3);
    }
    
    // ==================== Advanced Risk Management ====================
    
    /**
     * Check if max loss exit is enabled.
     * Default: true
     */
    public boolean isMaxLossExitEnabled() {
        return getBooleanProperty("MAX_LOSS_EXIT_ENABLED", true);
    }
    
    /**
     * Get maximum loss percent before auto-exit on UNTRACKED positions
     * (positions where the bot has no in-memory TradePosition / stop info).
     * Tightened from 10% → 3% after the META incident: a 10% threshold was
     * silently relaxing every restart's stops from ~1.5% to ~10%.
     */
    public double getMaxLossPercent() {
        return getDoubleProperty("MAX_LOSS_PERCENT", 3.0);
    }

    /**
     * Per-position catastrophic-loss exit threshold (percent, positive number).
     * Trumps every other exit rule — if a tracked position's unrealized loss reaches
     * this threshold, the bot force-sells regardless of trailing-stop, time-stop,
     * scale-out, or any strategy state. Last-line defense against the META scenario
     * (broker-side stop failed silently, position drifted past the strategy stop).
     * Default: 5%. Set higher than the per-strategy stop-loss percent so it only
     * fires when normal stops fail to trigger.
     */
    public double getCatastrophicLossPercent() {
        return getDoubleProperty("CATASTROPHIC_LOSS_PERCENT", 5.0);
    }

    public boolean isCatastrophicLossExitEnabled() {
        return getBooleanProperty("CATASTROPHIC_LOSS_EXIT_ENABLED", true);
    }

    /**
     * Hours before a known earnings announcement to force-exit any open position
     * in that symbol. Distinct from {@link #getEarningsBlackoutHoursBefore()},
     * which only blocks new ENTRIES. Default 24h — set to 0 to disable the
     * pre-earnings exit while keeping entry blackout intact.
     */
    public int getPreEarningsExitHoursBefore() {
        return getIntProperty("PRE_EARNINGS_EXIT_HOURS_BEFORE", 24);
    }

    public boolean isPreEarningsExitEnabled() {
        return getBooleanProperty("PRE_EARNINGS_EXIT_ENABLED", true);
    }

    /**
     * Get maximum hold time in hours before auto-exit.
     * Default: 48 hours (2 days)
     */
    public int getMaxHoldTimeHours() {
        return getIntProperty("MAX_HOLD_TIME_HOURS", 48);
    }

    /**
     * Hard cap: close ANY position (profitable or losing) after this many hours.
     * Prevents indefinite hold of stalled losers that never trigger SL.
     * Default: 240 hours (10 days)
     */
    public int getMaxAbsoluteHoldHours() {
        return getIntProperty("MAX_ABSOLUTE_HOLD_HOURS", 240);
    }
    
    /**
     * Check if portfolio stop loss is enabled.
     * Default: true
     */
    public boolean isPortfolioStopLossEnabled() {
        return getBooleanProperty("PORTFOLIO_STOP_LOSS_ENABLED", true);
    }
    
    /**
     * Get portfolio-level stop loss percent.
     * Default: 5.0 (5%)
     */
    public double getPortfolioStopLossPercent() {
        return getDoubleProperty("PORTFOLIO_STOP_LOSS_PERCENT", 5.0);
    }
    
    // ==================== Advanced Regime Detection ====================
    
    /**
     * Check if advanced regime detection is enabled.
     * Default: true
     */
    public boolean isRegimeDetectionEnabled() {
        return getBooleanProperty("REGIME_DETECTION_ENABLED", true);
    }
    
    /**
     * Get short-term moving average period for trend analysis.
     * Default: 50 days
     */
    public int getRegimeMAShort() {
        return getIntProperty("REGIME_MA_SHORT", 50);
    }
    
    /**
     * Get long-term moving average period for trend analysis.
     * Default: 200 days
     */
    public int getRegimeMALong() {
        return getIntProperty("REGIME_MA_LONG", 200);
    }
    
    /**
     * Get volume analysis period.
     * Default: 20 days
     */
    public int getRegimeVolumePeriod() {
        return getIntProperty("REGIME_VOLUME_PERIOD", 20);
    }
    
    /**
     * Get breadth threshold for regime classification.
     * Default: 0.6 (60%)
     */
    public double getRegimeBreadthThreshold() {
        return getDoubleProperty("REGIME_BREADTH_THRESHOLD", 0.6);
    }
    
    /**
     * Get regime update interval in minutes (for caching).
     * Default: 15 minutes
     */
    public int getRegimeUpdateIntervalMinutes() {
        return getIntProperty("REGIME_UPDATE_INTERVAL_MINUTES", 15);
    }
    
    // ==================== Multi-Timeframe Analysis ====================
    
    /**
     * Check if multi-timeframe analysis is enabled.
     * Default: true
     */
    public boolean isMultiTimeframeEnabled() {
        return getBooleanProperty("MULTI_TIMEFRAME_ENABLED", true);
    }
    
    /**
     * Get list of timeframes to analyze.
     * Default: 15M,1H,1D
     */
    public List<String> getMultiTimeframeTimeframes() {
        String timeframes = getProperty("MULTI_TIMEFRAME_TIMEFRAMES", "15M,1H,1D");
        return Arrays.asList(timeframes.split(","));
    }
    
    /**
     * Check if timeframe alignment is required before trading.
     * Default: true
     */
    public boolean isMultiTimeframeRequireAlignment() {
        return getBooleanProperty("MULTI_TIMEFRAME_REQUIRE_ALIGNMENT", true);
    }
    
    /**
     * Get minimum number of timeframes that must align.
     * Default: 1 — daily trend confirming direction is sufficient; 15M used for entry timing.
     * Setting 2 blocks all entries in slow grind-up markets (daily up, intraday choppy).
     */
    public int getMultiTimeframeMinAligned() {
        return getIntProperty("MULTI_TIMEFRAME_MIN_ALIGNED", 1);
    }
    
    /**
     * Get primary timeframe for regime detection.
     * Default: 1D (daily)
     */
    public String getMultiTimeframePrimary() {
        return getProperty("MULTI_TIMEFRAME_PRIMARY", "1D");
    }
    
    /**
     * Get entry timeframe for precise timing.
     * Default: 15M (15-minute)
     */
    public String getMultiTimeframeEntryTimeframe() {
        return getProperty("MULTI_TIMEFRAME_ENTRY", "15M");
    }
    
    // ==================== Advanced Position Sizing ====================
    
    /**
     * Get position sizing method.
     * Options: KELLY, VOLATILITY, FIXED
     * Default: KELLY
     */
    public String getPositionSizingMethod() {
        return getProperty("POSITION_SIZING_METHOD", "KELLY");
    }

    /**
     * Automatic performance-based tuning of sizing parameters, distinct from
     * ADAPTIVE_SIZING_ENABLED (the separate ML confidence sizing overlay).
     * Set false for a strictly FIXED sizing policy (other explicit risk caps
     * still apply). The historical enabled default is preserved to avoid
     * silently lifting performance-based risk reductions on upgrade.
     */
    public boolean isPositionSizingAutoTuningEnabled() {
        return getBooleanProperty("POSITION_SIZING_AUTO_TUNING_ENABLED", true);
    }
    
    /**
     * Get Kelly Criterion fraction (safety factor).
     * Default: 0.25 (25% of full Kelly)
     */
    public double getPositionSizingKellyFraction() {
        return getDoubleProperty("POSITION_SIZING_KELLY_FRACTION", 0.25);
    }
    
    /**
     * Get Kelly Criterion risk/reward ratio.
     * Default: 2.0 (2:1 reward:risk)
     */
    public double getPositionSizingKellyRiskReward() {
        return getDoubleProperty("POSITION_SIZING_KELLY_RISK_REWARD", 2.0);
    }
    
    /**
     * Get default win rate for new symbols.
     * Default: 0.55 (55%)
     */
    public double getPositionSizingDefaultWinRate() {
        return getDoubleProperty("POSITION_SIZING_DEFAULT_WIN_RATE", 0.50);
    }
    
    /**
     * Get volatility-based risk percent.
     * Default: 0.02 (2% of equity)
     */
    public double getPositionSizingVolatilityRiskPercent() {
        return getDoubleProperty("POSITION_SIZING_VOLATILITY_RISK_PERCENT", 0.02);
    }
    
    /**
     * Check if volatility adjustment is enabled.
     * Default: true
     */
    public boolean isPositionSizingVolatilityAdjustEnabled() {
        return getBooleanProperty("POSITION_SIZING_VOLATILITY_ADJUST_ENABLED", true);
    }
    
    /**
     * Get volatility multiplier for size adjustment.
     * Default: 20.0
     */
    public double getPositionSizingVolatilityMultiplier() {
        return getDoubleProperty("POSITION_SIZING_VOLATILITY_MULTIPLIER", 20.0);
    }
    
    /**
     * Get fixed percentage for position sizing.
     * Default: 0.10 (10% of equity)
     */
    public double getPositionSizingFixedPercent() {
        return getDoubleProperty("POSITION_SIZING_FIXED_PERCENT", 0.10);
    }

    /**
     * Afternoon position sizing percentage (after 13:30 ET).
     * Reduced from the normal fixed percent to limit exposure during low-liquidity
     * afternoon hours when spreads widen and trend reversals are more common.
     * Default: 0.12 (12% of equity, vs 20% normal)
     */
    public double getAfternoonPositionSizingPercent() {
        return getDoubleProperty("POSITION_SIZING_AFTERNOON_PERCENT", 0.12);
    }
    
    /**
     * Get maximum position size as percent of equity.
     * Default: 0.20 (20% of equity)
     */
    public double getPositionSizingMaxPercent() {
        return getDoubleProperty("POSITION_SIZING_MAX_PERCENT", 0.20);
    }
    
    /**
     * Get minimum position size as percent of equity.
     * Default: 0.02 (2% of equity)
     */
    public double getPositionSizingMinPercent() {
        return getDoubleProperty("POSITION_SIZING_MIN_PERCENT", 0.02);
    }
    
    /**
     * Check if correlation-based position limits are enabled.
     * Default: true
     */
    public boolean isPositionSizingCorrelationLimitEnabled() {
        return getBooleanProperty("POSITION_SIZING_CORRELATION_LIMIT_ENABLED", true);
    }
    
    /**
     * Get maximum number of correlated positions allowed.
     * Default: 5
     */
    public int getPositionSizingMaxCorrelatedPositions() {
        return getIntProperty("POSITION_SIZING_MAX_CORRELATED_POSITIONS", 5);
    }
    
    // ==================== EOD Exit Configuration ====================
    
    /** When true, WEAK_BULL no longer takes new entries from the MACD "sustained uptrend" fallback. */
    public boolean isWeakBullMacdFallbackDisabled() {
        return getBooleanProperty("WEAK_BULL_MACD_FALLBACK_DISABLED", false);
    }

    /** When true, WEAK_BULL no longer takes new entries from the "MTF Trend Entry (Weak Bull)" last resort. */
    public boolean isWeakBullMtfTrendEntryDisabled() {
        return getBooleanProperty("WEAK_BULL_MTF_TREND_ENTRY_DISABLED", false);
    }

    /** When true, StrategyManager's direct "MTF Direct Buy" path (any regime) falls through to
     *  evaluateWithHistory() instead of buying immediately on high MTF confidence alone. */
    public boolean isMtfDirectBuyDisabled() {
        return getBooleanProperty("MTF_DIRECT_BUY_DISABLED", false);
    }

    // ---- Rolling-expectancy symbol gate (replaces the permanent all-time win-rate ban) ----
    public int getWinRateGateWindowDays() { return getIntProperty("WINRATE_GATE_WINDOW_DAYS", 30); }
    public int getWinRateGateWindowTrades() { return getIntProperty("WINRATE_GATE_WINDOW_TRADES", 12); }
    public int getWinRateGateMinTrades() { return getIntProperty("WINRATE_GATE_MIN_TRADES", 6); }
    public double getWinRateGateMaxWinRate() { return getDoubleProperty("WINRATE_GATE_MAX_WIN_RATE", 0.35); }

    // 2026-11-20: pure-expectancy criterion, independent of win rate. The check above requires
    // BOTH winRate < MAX_WIN_RATE(0.35) AND avgReturnPct < 0 -- structurally unable to catch a
    // symbol that wins MORE than 35% of the time but still loses money on average. Confirmed live
    // (Nov 19 WEAK_BULL regime breakdown, 176 non-scalp trades): XLV 56% WR but net -$2.29/25
    // trades (avg -0.0251%), XLE 50% WR but net -$1.48/20 trades (avg -0.0306%) -- both comfortably
    // above the win-rate floor, so the existing gate never even considers them. OFF by default
    // pending backtest validation -- see decision_log.md, Nov 20 2026 entry.
    public boolean isExpectancyGateEnabled() { return getBooleanProperty("WINRATE_GATE_EXPECTANCY_ENABLED", false); }
    public double getExpectancyGateMinAvgReturnPct() { return getDoubleProperty("WINRATE_GATE_MIN_AVG_RETURN_PCT", -0.05); }

    // ---- Event-day (earnings-gap) entry gate for single stocks ----
    /** Default true; a mocked Config returns false so unit tests are unaffected. */
    public boolean isEventDayGateEnabled() { return getBooleanProperty("EVENT_DAY_GATE_ENABLED", true); }
    public double getEventDayGapPercent() { return getDoubleProperty("EVENT_DAY_GAP_PERCENT", 3.0); }
    public String getSingleStockSymbols() {
        return getProperty("SINGLE_STOCK_SYMBOLS", "AAPL,MSFT,NVDA,META,AMZN,GOOGL,TSLA,AMD,ORCL,NFLX");
    }

    // ---- Daily close digest ----
    public double getDigestGapAlertUsd() { return getDoubleProperty("DIGEST_GAP_ALERT_USD", 1.0); }

    public boolean isEodExitEnabled() {
        return getBooleanProperty("EOD_EXIT_ENABLED", true);
    }

    public String getEodExitTime() {
        return getProperty("EOD_EXIT_TIME", "15:45");
    }

    /** Minutes before EOD exit to stop accepting new entries. Default 15 → no new entries after 15:15. */
    public int getEodEntryCutoffMinutes() {
        return getIntProperty("EOD_ENTRY_CUTOFF_MINUTES", 15);
    }

    /**
     * Minutes before EOD exit to stop accepting new MAIN strategy entries.
     * Scalp entries (scalpOverrides != null) are exempt — they use a 0.7% TP achievable in minutes.
     * Main strategy targets 1.5% and needs 3-4 hours in a WEAK_BULL grind.
     * Default 120 → no main entries after 13:45 with EOD at 15:45.
     */
    public int getMainEodEntryCutoffMinutes() {
        return getIntProperty("MAIN_EOD_ENTRY_CUTOFF_MINUTES", 120);
    }
    
    // ==================== Time-Based Profit Taking ====================
    
    public boolean isTimeBasedProfitEnabled() {
        return getBooleanProperty("TIME_BASED_PROFIT_ENABLED", false);
    }
    
    public double getTimeHeld1HourProfit() {
        return getDoubleProperty("TIME_HELD_1_HOUR_PROFIT", 0.5);
    }
    
    public int getTimeHeld1HourExit() {
        return getIntProperty("TIME_HELD_1_HOUR_EXIT", 25);
    }
    
    public double getTimeHeld2HourProfit() {
        return getDoubleProperty("TIME_HELD_2_HOUR_PROFIT", 0.75);
    }
    
    public int getTimeHeld2HourExit() {
        return getIntProperty("TIME_HELD_2_HOUR_EXIT", 25);
    }
    
    public double getTimeHeld4HourProfit() {
        return getDoubleProperty("TIME_HELD_4_HOUR_PROFIT", 1.0);
    }
    
    public int getTimeHeld4HourExit() {
        return getIntProperty("TIME_HELD_4_HOUR_EXIT", 50);
    }
    
    // ==================== Volatility-Adjusted Targets ====================
    
    public boolean isVolatilityAdjustedTargets() {
        return getBooleanProperty("VOLATILITY_ADJUSTED_TARGETS", false);
    }
    
    public double getLowVixTarget() {
        return getDoubleProperty("LOW_VIX_TARGET", 0.5);
    }
    
    public double getNormalVixTarget() {
        return getDoubleProperty("NORMAL_VIX_TARGET", 1.0);
    }
    
    public double getHighVixTarget() {
        return getDoubleProperty("HIGH_VIX_TARGET", 1.5);
    }
    
    public int getVixLowThreshold() {
        return getIntProperty("VIX_LOW_THRESHOLD", 15);
    }
    
    public int getVixHighThreshold() {
        return getIntProperty("VIX_HIGH_THRESHOLD", 20);
    }
    
    // ==================== Win Rate Adaptive Sizing ====================
    
    public boolean isAdaptiveSizingEnabled() {
        return getBooleanProperty("ADAPTIVE_SIZING_ENABLED", true);
    }
    
    public double getHighWinRateMultiplier() {
        return getDoubleProperty("HIGH_WIN_RATE_MULTIPLIER", 1.2);
    }
    
    public double getLowWinRateMultiplier() {
        return getDoubleProperty("LOW_WIN_RATE_MULTIPLIER", 0.7);
    }
    
    public int getHighWinRateThreshold() {
        return getIntProperty("HIGH_WIN_RATE_THRESHOLD", 70);
    }
    
    public int getLowWinRateThreshold() {
        return getIntProperty("LOW_WIN_RATE_THRESHOLD", 50);
    }
    
    // ==================== Correlation Limits ====================
    
    public boolean isCorrelationLimitsEnabled() {
        return getBooleanProperty("CORRELATION_LIMITS_ENABLED", false);
    }
    
    public int getMaxCorrelatedPositions() {
        return getIntProperty("MAX_CORRELATED_POSITIONS", 2);
    }
    
    public double getCorrelationThreshold() {
        return getDoubleProperty("CORRELATION_THRESHOLD", 0.7);
    }
    
    // ==================== Profit Target Ladder ====================
    
    public boolean isProfitLadderEnabled() {
        return getBooleanProperty("PROFIT_LADDER_ENABLED", false);
    }
    
    public double getLadderLevel1Percent() {
        return getDoubleProperty("LADDER_LEVEL_1_PERCENT", 0.5);
    }
    
    public int getLadderLevel1Exit() {
        return getIntProperty("LADDER_LEVEL_1_EXIT", 20);
    }
    
    public double getLadderLevel2Percent() {
        return getDoubleProperty("LADDER_LEVEL_2_PERCENT", 0.75);
    }
    
    public int getLadderLevel2Exit() {
        return getIntProperty("LADDER_LEVEL_2_EXIT", 30);
    }
    
    public double getLadderLevel3Percent() {
        return getDoubleProperty("LADDER_LEVEL_3_PERCENT", 1.0);
    }
    
    public int getLadderLevel3Exit() {
        return getIntProperty("LADDER_LEVEL_3_EXIT", 30);
    }
    
    public double getLadderLevel4Percent() {
        return getDoubleProperty("LADDER_LEVEL_4_PERCENT", 1.5);
    }
    
    public int getLadderLevel4Exit() {
        return getIntProperty("LADDER_LEVEL_4_EXIT", 20);
    }
    
    // ==================== Aggressive Profit Protection ====================
    
    public boolean isAggressiveProfitLock() {
        return getBooleanProperty("AGGRESSIVE_PROFIT_LOCK", false);
    }
    
    public boolean isLockProfitAt03Percent() {
        return getBooleanProperty("LOCK_PROFIT_AT_0_3_PERCENT", false);
    }
    
    public boolean isNeverGoNegativeAfterPositive() {
        return getBooleanProperty("NEVER_GO_NEGATIVE_AFTER_POSITIVE", false);
    }
    
    // ==================== Breakeven Stops ====================
    
    public boolean isBreakevenStopEnabled() {
        return getBooleanProperty("BREAKEVEN_STOP_ENABLED", false);
    }
    
    public double getBreakevenTriggerPercent() {
        return getDoubleProperty("BREAKEVEN_TRIGGER_PERCENT", 0.5);
    }

    /**
     * VIX-scaled take-profit: lower VIX = tighter range = lower realistic TP.
     * Formula: clamp(VIX × 0.075, 0.60, 1.50)
     * Examples: VIX=12 → 0.90%, VIX=15 → 1.13%, VIX=20 → 1.50%.
     * Allows the bot to exit sooner on quiet days instead of waiting for an
     * unreachable 1.5% target while the market grinds sideways.
     */
    public double getVixScaledTakeProfit(double vix) {
        return Math.max(0.60, Math.min(1.50, vix * 0.075));
    }

    /**
     * VIX-scaled stop-loss: mirrors the TP formula to maintain a consistent ~1.15:1 R:R.
     * Formula: clamp(VIX × 0.065, 0.50, 1.0)
     * Examples: VIX=11 → 0.72%, VIX=15 → 0.98%, VIX=20+ → 1.0%.
     * Without this, SL stays flat at 1.0% while TP shrinks with VIX, creating
     * an unfavorable R:R below VIX=13.3 (need >55% win rate just to break even).
     */
    public double getVixScaledStopLoss(double vix) {
        return Math.max(0.50, Math.min(1.0, vix * 0.065));
    }

    // ==================== Power Hours / Lunch Blackout ====================

    /** Block new entries during the low-movement lunch period (typically 11:30am–2:30pm ET). */
    public boolean isLunchBlackoutEnabled() {
        return getBooleanProperty("LUNCH_BLACKOUT_ENABLED", false);
    }

    /** Start of the lunch blackout window in HH:mm format (ET). */
    public String getLunchBlackoutStart() {
        return getProperty("LUNCH_BLACKOUT_START", "11:30");
    }

    /** End of the lunch blackout window in HH:mm format (ET). */
    public String getLunchBlackoutEnd() {
        return getProperty("LUNCH_BLACKOUT_END", "14:30");
    }

    // ==================== VIX Entry Gate ====================

    /** Block new entries when VIX is below the configured minimum. */
    public boolean isVixEntryGateEnabled() {
        return getBooleanProperty("VIX_ENTRY_GATE_ENABLED", false);
    }

    /**
     * Minimum VIX required to open new positions.
     * Below VIX=13.3 the VIX-scaled TP (0.83%) is smaller than the SL (1.0%),
     * creating an unfavorable R:R and a market environment where daily ranges
     * are too tight for TP to be reliably reachable.
     */
    public double getVixEntryMinimum() {
        return getDoubleProperty("VIX_ENTRY_MINIMUM", 13.0);
    }

    // ==================== Stop Loss Cooldown ====================
    
    /** Cooldown period (ms) after stop loss before re-entry is allowed */
    public long getStopLossCooldownMs() {
        return getLongProperty("STOP_LOSS_COOLDOWN_MS", 30 * 60 * 1000); // Default 30 min
    }
    
    // ==================== Momentum Strategy Parameters ====================

    /**
     * Symbols that use MomentumStrategy instead of MACD/RSI.
     * These are trending assets (gold, safe havens, momentum tech, sector leaders).
     */
    public java.util.Set<String> getMomentumAssets() {
        String symbols = getProperty("MOMENTUM_ASSETS",
            "GLD,SLV,TLT,XLU,NVDA,TSLA,META,XLE,XLK,XOP,URA,GRID");
        return java.util.Set.copyOf(java.util.Arrays.asList(symbols.split(",")));
    }

    public java.util.Set<String> getInverseEtfSymbols() {
        String symbols = getProperty("INVERSE_ETF_SYMBOLS", "SH,PSQ,RWM,DOG,SQQQ");
        return java.util.Set.copyOf(java.util.Arrays.asList(symbols.split(",")));
    }

    public double getMomentumRsiBuyMin() {
        return getDoubleProperty("MOMENTUM_RSI_BUY_MIN", 45.0);
    }
    
    public double getMomentumRsiBuyMax() {
        return getDoubleProperty("MOMENTUM_RSI_BUY_MAX", 65.0);
    }
    
    public double getMomentumRsiSellThreshold() {
        return getDoubleProperty("MOMENTUM_RSI_SELL_THRESHOLD", 72.0);
    }
    
    public double getMomentumMinPercent() {
        return getDoubleProperty("MOMENTUM_MIN_PERCENT", 0.5);
    }
    
    public int getMomentumConfirmationBars() {
        return getIntProperty("MOMENTUM_CONFIRMATION_BARS", 3);
    }
    
    public double getMomentumMaxAtrPercent() {
        return getDoubleProperty("MOMENTUM_MAX_ATR_PERCENT", 3.0);
    }
    
    public double getMomentumMaxAboveSmaPercent() {
        return getDoubleProperty("MOMENTUM_MAX_ABOVE_SMA_PERCENT", 5.0);
    }
    
    // ==================== Smart Entry Timing ====================
    
    public boolean isAvoidFirst15Minutes() {
        return getBooleanProperty("AVOID_FIRST_15_MINUTES", false);
    }
    
    public boolean isAvoidLast30Minutes() {
        return getBooleanProperty("AVOID_LAST_30_MINUTES", false);
    }
    
    public String getBestEntryWindowStart() {
        return getProperty("BEST_ENTRY_WINDOW_START", "10:00");
    }
    
    public String getBestEntryWindowEnd() {
        return getProperty("BEST_ENTRY_WINDOW_END", "15:00");
    }
    
    // ==================== Position Concentration Limits ====================
    
    public int getMaxCapitalPerSymbol() {
        return getIntProperty("MAX_CAPITAL_PER_SYMBOL", 25);
    }
    
    public int getMaxCapitalPerSector() {
        return getIntProperty("MAX_CAPITAL_PER_SECTOR", 40);
    }
    
    // ==================== Daily Profit Target ====================
    
    public boolean isDailyProfitTargetEnabled() {
        return getBooleanProperty("DAILY_PROFIT_TARGET_ENABLED", true);
    }

    public double getDailyProfitTarget() {
        return getDoubleProperty("DAILY_PROFIT_TARGET", 10.0);
    }

    public boolean isDailyMaxLossEnabled() {
        return getBooleanProperty("DAILY_MAX_LOSS_ENABLED", true);
    }

    // Stop new entries when today's realized losses exceed this % of equity (default 3%).
    public double getDailyMaxLossPercent() {
        return getDoubleProperty("DAILY_MAX_LOSS_PERCENT", 1.5);
    }
    
    public boolean isStopTradingWhenTargetHit() {
        return getBooleanProperty("STOP_TRADING_WHEN_TARGET_HIT", false);
    }
    
    public boolean isReduceRiskAfterTarget() {
        return getBooleanProperty("REDUCE_RISK_AFTER_TARGET", true);
    }
    
    // ==================== Dynamic Stops ====================
    
    public boolean isDynamicStopsEnabled() {
        return getBooleanProperty("DYNAMIC_STOPS_ENABLED", false);
    }
    
    public double getWeakMarketStopMultiplier() {
        return getDoubleProperty("WEAK_MARKET_STOP_MULTIPLIER", 0.7);
    }
    
    // ==================== Min Position Size ====================
    
    public double getMinPositionSizeDollars() {
        return getDoubleProperty("MIN_POSITION_SIZE_DOLLARS", 100.0);
    }
    
    public int getMaxPositionsAtOnce() {
        return getIntProperty("MAX_POSITIONS_AT_ONCE", 5);
    }

    // 2026-11-05: VIX-aware position-count scaling (catalog item, built for same-day readiness).
    // Scale-DOWN only by design -- never raises the cap above MAX_POSITIONS_AT_ONCE, only reduces
    // it during high volatility. getMaxPositionsAtOnce() stays the single source of truth for the
    // normal-conditions cap; this only ever tightens it. OFF by default pending validation --
    // see decision_log.md for why this wasn't flipped on without a clean backtest first.
    public boolean isVixPositionScalingEnabled() {
        return getBooleanProperty("VIX_POSITION_SCALING_ENABLED", false);
    }

    /** VIX level at/above which the position cap is reduced. Matches ProfileManager's existing
     *  HIGH_VOLATILITY regime-override threshold (VIX > 25) for consistency with that signal. */
    public double getVixPositionScalingHighThreshold() {
        return getDoubleProperty("VIX_POSITION_SCALING_HIGH_THRESHOLD", 25.0);
    }

    /** Max concurrent positions once VIX reaches the threshold above. */
    public int getVixPositionScalingHighVixMaxPositions() {
        return getIntProperty("VIX_POSITION_SCALING_HIGH_VIX_MAX_POSITIONS", 2);
    }

    /** Effective position cap for the given VIX level, using getMaxPositionsAtOnce() as the base. */
    public int getEffectiveMaxPositions(double currentVix) {
        return getEffectiveMaxPositions(getMaxPositionsAtOnce(), currentVix);
    }

    /** Effective position cap given an explicit base (e.g. the harness's own maxPositions
     *  parameter, which can differ from getMaxPositionsAtOnce() via a backtest override) --
     *  unchanged unless VIX scaling is enabled and VIX is at/above the high threshold, in which
     *  case it's reduced (never raised) to the high-VIX cap. */
    public int getEffectiveMaxPositions(int basePositions, double currentVix) {
        if (isVixPositionScalingEnabled() && currentVix >= getVixPositionScalingHighThreshold()) {
            return Math.min(basePositions, getVixPositionScalingHighVixMaxPositions());
        }
        return basePositions;
    }

    public int getMaxTradesPerDay() {
        return getIntProperty("MAX_TRADES_PER_DAY", 8);
    }
    
    // ==================== PHASE 2: ADVANCED PROFIT FEATURES ====================
    
    // Feature 16: Smart Capital Reserve
    public double getSmartCapitalReservePercent() {
        return getDoubleProperty("SMART_CAPITAL_RESERVE_PERCENT", 0.03);
    }
    
    // Feature 17: PDT-Aware Profit Taking
    public boolean isPDTAwareProfitTaking() {
        return getBooleanProperty("PDT_AWARE_PROFIT_TAKING", true);
    }
    
    public double getPDTPartialExitPercent() {
        return getDoubleProperty("PDT_PARTIAL_EXIT_PERCENT", 0.50);
    }
    
    // Feature 18: Micro-Position Scaling
    public boolean isMicroPositionScalingEnabled() {
        return getBooleanProperty("MICRO_POSITION_SCALING", true);
    }
    
    public double getMicroScalingInitialPercent() {
        return getDoubleProperty("MICRO_SCALING_INITIAL_PERCENT", 0.50);
    }
    
    public double getMicroScalingLevel1Profit() {
        return getDoubleProperty("MICRO_SCALING_LEVEL1_PROFIT", 0.5);
    }
    
    public double getMicroScalingLevel2Profit() {
        return getDoubleProperty("MICRO_SCALING_LEVEL2_PROFIT", 1.0);
    }
    
    // Feature 19: Opportunity Tracking
    public boolean isTrackMissedOpportunities() {
        return getBooleanProperty("TRACK_MISSED_OPPORTUNITIES", true);
    }
    
    // Feature 20: Dynamic Stop Tightening
    public boolean isDynamicStopTighteningEnabled() {
        return getBooleanProperty("DYNAMIC_STOP_TIGHTENING", true);
    }
    
    public double getStopTightenLevel1Profit() {
        return getDoubleProperty("STOP_TIGHTEN_LEVEL1_PROFIT", 0.5);
    }
    
    public double getStopTightenLevel2Profit() {
        return getDoubleProperty("STOP_TIGHTEN_LEVEL2_PROFIT", 1.0);
    }
    
    public double getStopTightenLevel3Profit() {
        return getDoubleProperty("STOP_TIGHTEN_LEVEL3_PROFIT", 2.0);
    }
    
    // Feature 21: Profit Velocity Exit
    public boolean isProfitVelocityExitEnabled() {
        return getBooleanProperty("PROFIT_VELOCITY_EXIT", true);
    }
    
    public double getVelocityDropThreshold() {
        return getDoubleProperty("VELOCITY_DROP_THRESHOLD", 0.50);
    }
    
    public double getMinProfitForVelocityExit() {
        return getDoubleProperty("MIN_PROFIT_FOR_VELOCITY_EXIT", 0.3);
    }
    
    // Feature 22: Correlation-Based Exits
    public boolean isCorrelationExitEnabled() {
        return getBooleanProperty("CORRELATION_EXIT_ENABLED", true);
    }
    
    public double getCorrelationExitThreshold() {
        return getDoubleProperty("CORRELATION_EXIT_THRESHOLD", 0.7);
    }
    
    // Feature 23: EOD Profit Lock
    public boolean isEODProfitLockEnabled() {
        return getBooleanProperty("EOD_PROFIT_LOCK", true);
    }
    
    public String getEODProfitLockTime() {
        return getProperty("EOD_PROFIT_LOCK_TIME", "15:30");
    }
    
    public int getEODProfitLockMinHoldHours() {
        return getIntProperty("EOD_PROFIT_LOCK_MIN_HOLD_HOURS", 4);
    }
    
    // Feature 24: Adaptive Position Limits
    public boolean isAdaptivePositionLimitsEnabled() {
        return getBooleanProperty("ADAPTIVE_POSITION_LIMITS", true);
    }
    
    public int getAdaptivePositionLimit(double winRate) {
        if (!isAdaptivePositionLimitsEnabled()) {
            return getMaxPositionsAtOnce();
        }
        
        if (winRate >= 0.70) return 5;
        if (winRate >= 0.60) return 4;
        return 3;
    }
    
    // Feature 25: Quick Profit Scalping
    public boolean isQuickProfitScalpingEnabled() {
        return getBooleanProperty("QUICK_PROFIT_SCALPING", true);
    }
    
    public double getQuickScalp15MinProfit() {
        return getDoubleProperty("QUICK_SCALP_15MIN_PROFIT", 0.3);
    }
    
    public double getQuickScalp30MinProfit() {
        return getDoubleProperty("QUICK_SCALP_30MIN_PROFIT", 0.5);
    }
    
    public double getQuickScalpExitPercent() {
        return getDoubleProperty("QUICK_SCALP_EXIT_PERCENT", 0.50);
    }
    
    // ==================== PHASE 3: ADVANCED FEATURES ====================
    
    // Feature 26: ML-Based Entry Scoring
    public boolean isMLEntryScoringEnabled() {
        return getBooleanProperty("ML_ENTRY_SCORING_ENABLED", false);
    }
    
    public double getMLMinScore() {
        return getDoubleProperty("ML_MIN_SCORE", 45.0);
    }
    
    public double getMLScoreTechnicalWeight() {
        return getDoubleProperty("ML_SCORE_TECHNICAL_WEIGHT", 0.3);
    }
    
    public double getMLScoreSentimentWeight() {
        return getDoubleProperty("ML_SCORE_SENTIMENT_WEIGHT", 0.3);
    }
    
    public double getMLScoreVolumeWeight() {
        return getDoubleProperty("ML_SCORE_VOLUME_WEIGHT", 0.2);
    }
    
    public double getMLScoreMomentumWeight() {
        return getDoubleProperty("ML_SCORE_MOMENTUM_WEIGHT", 0.2);
    }
    
    // Feature 27: Multi-Timeframe Confirmation
    public boolean isMultiTimeframeConfirmation() {
        return getBooleanProperty("MULTI_TIMEFRAME_CONFIRMATION", true);
    }
    
    public int getMTFRequireAgreement() {
        return getIntProperty("MTF_REQUIRE_AGREEMENT", 2);
    }
    
    // Feature 28: Volume Profile
    public boolean isVolumeProfileEnabled() {
        return getBooleanProperty("VOLUME_PROFILE_ENABLED", true);
    }
    
    public double getVolumeNodeThreshold() {
        return getDoubleProperty("VOLUME_NODE_THRESHOLD", 0.015);
    }
    
    // Feature 29: Market Breadth Filter
    public boolean isMarketBreadthFilter() {
        return getBooleanProperty("MARKET_BREADTH_FILTER", true);
    }
    
    public double getMinBreadthRatio() {
        return getDoubleProperty("MIN_BREADTH_RATIO", 0.40);
    }
    
    // Feature 30: Adaptive Position Sizing (new methods for Phase 3)
    public double getAdaptiveSizeMin() {
        return getDoubleProperty("ADAPTIVE_SIZE_MIN", 2.0);
    }
    
    public double getAdaptiveSizeBase() {
        return getDoubleProperty("ADAPTIVE_SIZE_BASE", 4.0);
    }
    
    public double getAdaptiveSizeMax() {
        return getDoubleProperty("ADAPTIVE_SIZE_MAX", 8.0);
    }
    
    public double getAdaptiveSizeHighConfidence() {
        return getDoubleProperty("ADAPTIVE_SIZE_HIGH_CONFIDENCE", 85.0);
    }
    
    public double getAdaptiveSizeVixThreshold() {
        return getDoubleProperty("ADAPTIVE_SIZE_VIX_THRESHOLD", 25.0);
    }
    
    // Feature 31: Correlation-Based Sizing (new method for Phase 3)
    public boolean isCorrelationSizingEnabled() {
        return getBooleanProperty("CORRELATION_SIZING_ENABLED", true);
    }
    
    public double getCorrelationSizeReduction() {
        return getDoubleProperty("CORRELATION_SIZE_REDUCTION", 0.5);
    }
    
    // Feature 32: Auto Rebalancing
    public boolean isAutoRebalanceEnabled() {
        return getBooleanProperty("AUTO_REBALANCE_ENABLED", true);
    }
    
    public double getRebalanceThreshold() {
        return getDoubleProperty("REBALANCE_THRESHOLD", 40.0);
    }
    
    public double getRebalanceTrimPercent() {
        return getDoubleProperty("REBALANCE_TRIM_PERCENT", 50.0);
    }
    
    public int getRebalanceCheckIntervalHours() {
        return getIntProperty("REBALANCE_CHECK_INTERVAL_HOURS", 1);
    }
    
    // Feature 33: Trailing Profit Targets
    public boolean isTrailingTargetsEnabled() {
        return getBooleanProperty("TRAILING_TARGETS_ENABLED", true);
    }
    
    public double getTrailLevel1Profit() {
        return getDoubleProperty("TRAIL_LEVEL_1_PROFIT", 1.0);
    }
    
    public double getTrailLevel1Lock() {
        return getDoubleProperty("TRAIL_LEVEL_1_LOCK", 50.0);
    }
    
    public double getTrailLevel1Trail() {
        return getDoubleProperty("TRAIL_LEVEL_1_TRAIL", 0.5);
    }
    
    public double getTrailLevel2Profit() {
        return getDoubleProperty("TRAIL_LEVEL_2_PROFIT", 2.0);
    }
    
    public double getTrailLevel2Lock() {
        return getDoubleProperty("TRAIL_LEVEL_2_LOCK", 75.0);
    }
    
    public double getTrailLevel2Trail() {
        return getDoubleProperty("TRAIL_LEVEL_2_TRAIL", 0.3);
    }
    
    // Feature 34: Time-Decay Exits
    public boolean isTimeDecayExits() {
        return getBooleanProperty("TIME_DECAY_EXITS", true);
    }
    
    public double getFlatPositionHours() {
        return getDoubleProperty("FLAT_POSITION_HOURS", 2);
    }
    
    public double getFlatPositionThreshold() {
        return getDoubleProperty("FLAT_POSITION_THRESHOLD", 0.2);
    }
    
    // Feature 35: Momentum Acceleration Exits
    public boolean isMomentumAccelerationExits() {
        return getBooleanProperty("MOMENTUM_ACCELERATION_EXITS", true);
    }
    
    public double getAccelerationThreshold() {
        return getDoubleProperty("ACCELERATION_THRESHOLD", 1.0);
    }
    
    public double getAccelerationExitPercent() {
        return getDoubleProperty("ACCELERATION_EXIT_PERCENT", 75.0);
    }
    
    // Feature 36: Stock Lending Tracking
    public boolean isStockLendingTracking() {
        return getBooleanProperty("STOCK_LENDING_TRACKING", true);
    }
    
    public int getLendingReportIntervalHours() {
        return getIntProperty("LENDING_REPORT_INTERVAL_HOURS", 24);
    }
    
    // Options Trading Features
    public boolean isOptionsEnabled() {
        return isLongStraddleEnabled() || isIronButterflyEnabled() || isCalendarSpreadEnabled();
    }
    
    public boolean isLongStraddleEnabled() {
        return getBooleanProperty("LONG_STRADDLE_ENABLED", false);
    }
    
    public double getStraddleMinVix() {
        return getDoubleProperty("STRADDLE_MIN_VIX", 25.0);
    }
    
    public double getStraddleMaxCostPercent() {
        return getDoubleProperty("STRADDLE_MAX_COST_PERCENT", 5.0);
    }
    
    public boolean isStraddleEarningsOnly() {
        return getBooleanProperty("STRADDLE_EARNINGS_ONLY", true);
    }
    
    public boolean isIronButterflyEnabled() {
        return getBooleanProperty("IRON_BUTTERFLY_ENABLED", false);
    }
    
    public double getButterflyMaxVix() {
        return getDoubleProperty("BUTTERFLY_MAX_VIX", 20.0);
    }
    
    public double getButterflyWingWidth() {
        return getDoubleProperty("BUTTERFLY_WING_WIDTH", 5.0);
    }
    
    public boolean isCalendarSpreadEnabled() {
        return getBooleanProperty("CALENDAR_SPREAD_ENABLED", false);
    }
    
    public int getCalendarNearDays() {
        return getIntProperty("CALENDAR_NEAR_DAYS", 7);
    }
    
    public int getCalendarFarDays() {
        return getIntProperty("CALENDAR_FAR_DAYS", 14);
    }
    
    // Options Risk Management
    public boolean isOptionsRiskManagement() {
        return getBooleanProperty("OPTIONS_RISK_MANAGEMENT", true);
    }
    
    public double getOptionsMaxLossPercent() {
        return getDoubleProperty("OPTIONS_MAX_LOSS_PERCENT", 50.0);
    }
    
    public int getOptionsExitDaysBeforeExp() {
        return getIntProperty("OPTIONS_EXIT_DAYS_BEFORE_EXP", 1);
    }
    
    public double getOptionsMaxAllocation() {
        return getDoubleProperty("OPTIONS_MAX_ALLOCATION", 10.0);
    }
    
    public double getOptionsMaxPerPosition() {
        return getDoubleProperty("OPTIONS_MAX_PER_POSITION", 5.0);
    }
    
    // Feature 41: Position Health Scoring
    public boolean isPositionHealthScoring() {
        return getBooleanProperty("POSITION_HEALTH_SCORING", true);
    }
    
    // Feature 42: Smart Order Routing
    public boolean isSmartOrderRouting() {
        return getBooleanProperty("SMART_ORDER_ROUTING", true);
    }

    public double getWideSpreadThreshold() {
        return getDoubleProperty("WIDE_SPREAD_THRESHOLD", 0.005);
    }

    // ==================== Multi-Broker Configuration ====================

    /**
     * Broker allocation string. Format: "alpaca:100" (broker_name:capital_percent) — this bot
     * only trades via Alpaca; {@link com.trading.bot.MultiBrokerOrchestrator#createBrokerClient}
     * rejects any other name.
     */
    public String getBrokersAllocation() {
        return getProperty("BROKERS", "");
    }

    public boolean isMultiBrokerEnabled() {
        String v = getBrokersAllocation();
        // Requires a valid "name:percent" entry (colon present), e.g. BROKERS=alpaca:100.
        return v != null && !v.isBlank() && v.contains(":");
    }

    // ==================== Profitability Improvement Knobs (2026-04 batch) ====================
    // Per-symbol post-loss cooldown
    public long getPostLossCooldownMs() {
        return getLongProperty("POST_LOSS_COOLDOWN_MS", 24L * 60 * 60 * 1000); // 24h default
    }
    public long getPostLossCooldownExtendedMs() {
        return getLongProperty("POST_LOSS_COOLDOWN_EXTENDED_MS", 72L * 60 * 60 * 1000); // 72h after 2+ consecutive
    }
    public boolean isPerSymbolCooldownEnabled() {
        return getBooleanProperty("PER_SYMBOL_COOLDOWN_ENABLED", true);
    }

    // Winner runner: after TP is hit, sell 50% and let remaining 50% trail with a locked-in stop
    public boolean isWinnerRunnerEnabled() {
        return getBooleanProperty("WINNER_RUNNER_ENABLED", true);
    }
    public double getRunnerLockPct() {
        return getDoubleProperty("RUNNER_LOCK_PCT", 0.70); // lock in 70% of TP distance as minimum profit
    }

    // ATR-scaled stops
    public boolean isAtrStopsEnabled() {
        return getBooleanProperty("ATR_STOPS_ENABLED", true);
    }
    public int getAtrPeriodBars() {
        return getIntProperty("ATR_PERIOD_BARS", 14);
    }
    public double getAtrStopMultiplier() {
        return getDoubleProperty("ATR_STOP_MULTIPLIER", 2.0);
    }
    public double getAtrTakeProfitMultiplier() {
        return getDoubleProperty("ATR_TAKE_PROFIT_MULTIPLIER", 4.0);
    }
    public double getAtrStopFloorPercent() {
        return getDoubleProperty("ATR_STOP_FLOOR_PERCENT", 0.5); // never tighter than 0.5%
    }
    public double getAtrStopCeilingPercent() {
        return getDoubleProperty("ATR_STOP_CEILING_PERCENT", 5.0); // never wider than 5%
    }

    // Volatility-targeted (ATR-based) sizing
    public boolean isAtrSizingEnabled() {
        return getBooleanProperty("ATR_SIZING_ENABLED", true);
    }
    public double getAtrSizingRiskPercent() {
        return getDoubleProperty("ATR_SIZING_RISK_PERCENT", 0.01); // 1% of equity per trade
    }

    // Risk-parity sizing (2026-10-29): same constant-$-risk formula as ATR sizing above
    // (shares = equity x riskPct / (entry - stop)), but independent of ATR_STOPS_ENABLED /
    // ATR_SIZING_ENABLED -- those stay exactly as a prior session deliberately set them
    // (ATR stops were found to be 3x wider than intended at VIX~11, see config.properties'
    // own history). This uses whatever stop is ALREADY in force (the VIX-scaled or scalp
    // stop, unchanged) and only normalizes position SIZE so every trade risks a similar
    // dollar amount regardless of how wide that trade's own stop happens to be -- the
    // "volatility-targeted sizing" gap flagged in the Oct 2026 modernization review.
    public boolean isRiskParitySizingEnabled() {
        return getBooleanProperty("RISK_PARITY_SIZING_ENABLED", false);
    }

    // Correlation cap
    public boolean isCorrelationCapEnabled() {
        return getBooleanProperty("CORRELATION_CAP_ENABLED", true);
    }
    public double getCorrelationCapThreshold() {
        return getDoubleProperty("CORRELATION_CAP_THRESHOLD", 0.75);
    }
    public int getCorrelationCapMaxConcurrent() {
        return getIntProperty("CORRELATION_CAP_MAX_CONCURRENT", 2);
    }

    // Earnings blackout
    public boolean isEarningsBlackoutEnabled() {
        return getBooleanProperty("EARNINGS_BLACKOUT_ENABLED", true);
    }

    /**
     * Comma-separated list of symbols to never trade — covers IPOs, secondary offerings,
     * or any symbol with broker-imposed restrictions (e.g. fractional/margin not available).
     * Example: SYMBOL_BLACKOUT=SPACEX,SYMBOL2
     */
    public java.util.Set<String> getSymbolBlacklist() {
        String raw = getProperty("SYMBOL_BLACKOUT");
        if (raw == null || raw.isBlank()) return java.util.Set.of();
        return java.util.Arrays.stream(raw.split(","))
            .map(String::trim)
            .map(String::toUpperCase)
            .filter(s -> !s.isEmpty())
            .collect(java.util.stream.Collectors.toSet());
    }

    public int getEarningsBlackoutHoursBefore() {
        return getIntProperty("EARNINGS_BLACKOUT_HOURS_BEFORE", 24);
    }
    public int getEarningsBlackoutHoursAfter() {
        return getIntProperty("EARNINGS_BLACKOUT_HOURS_AFTER", 24);
    }
    public long getEarningsCacheTtlMs() {
        return getLongProperty("EARNINGS_CACHE_TTL_MS", 24L * 60 * 60 * 1000); // 24h
    }

    // Economic calendar blackout — FOMC, CPI, PCE, NFP release days
    // Dates are stored as comma-separated YYYY-MM-DD strings in config.properties.
    // New entries can be added at any time without redeploying — just update config and restart.
    public boolean isEconomicCalendarBlackoutEnabled() {
        return getBooleanProperty("ECONOMIC_BLACKOUT_ENABLED", true);
    }

    /**
     * Returns dates on which no new long entries are allowed due to high-impact macro events.
     * Format in config.properties: ECONOMIC_BLACKOUT_DATES=2026-07-30,2026-08-13,2026-09-17
     * Covers FOMC decisions, CPI, PCE, and NFP releases for the current quarter.
     */
    public java.util.Set<java.time.LocalDate> getEconomicBlackoutDates() {
        String raw = getProperty("ECONOMIC_BLACKOUT_DATES");
        if (raw == null || raw.isBlank()) return java.util.Set.of();
        return java.util.Arrays.stream(raw.split(","))
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .flatMap(s -> {
                try {
                    return java.util.stream.Stream.of(java.time.LocalDate.parse(s));
                } catch (java.time.format.DateTimeParseException e) {
                    logger.warn("Invalid ECONOMIC_BLACKOUT_DATES entry '{}' — expected YYYY-MM-DD", s);
                    return java.util.stream.Stream.empty();
                }
            })
            .collect(java.util.stream.Collectors.toSet());
    }

    // Scale-out at 1R
    public boolean isScaleOutEnabled() {
        return getBooleanProperty("SCALE_OUT_ENABLED", true);
    }
    public double getScaleOutTriggerR() {
        return getDoubleProperty("SCALE_OUT_TRIGGER_R", 1.0);
    }
    public double getScaleOutFraction() {
        return getDoubleProperty("SCALE_OUT_FRACTION", 0.5); // sell half at 1R
    }

    // Time-based stop (drift-out)
    public boolean isTimeStopEnabled() {
        return getBooleanProperty("TIME_STOP_ENABLED", true);
    }
    public int getTimeStopBars() {
        return getIntProperty("TIME_STOP_BARS", 3); // daily bars
    }
    public double getTimeStopMaxMoveR() {
        return getDoubleProperty("TIME_STOP_MAX_MOVE_R", 0.5); // if move <0.5R after N bars, exit
    }

    // Strategy-by-regime: tighten the routing (separate from existing default)
    public boolean isRegimeStrictRoutingEnabled() {
        return getBooleanProperty("REGIME_STRICT_ROUTING_ENABLED", true);
    }

    // No-trade window at the open (9:30-10:00 ET)
    public boolean isNoTradeOpenWindowEnabled() {
        return getBooleanProperty("NO_TRADE_OPEN_WINDOW_ENABLED", true);
    }
    public int getNoTradeOpenWindowMinutes() {
        return getIntProperty("NO_TRADE_OPEN_WINDOW_MINUTES", 30);
    }

    // ── Inverse ETF / bearish entry guards ──────────────────────────────────
    // Minimum VIX required before the bot may buy inverse ETFs in STRONG_BEAR.
    // Real bear markets have elevated VIX; low VIX + downtrend = chop, not crash.
    public double getBearEntryVixMinimum() {
        return getDoubleProperty("BEAR_ENTRY_VIX_MINIMUM", 20.0);
    }
    // Minutes the STRONG_BEAR regime must be active during market hours before
    // the first inverse ETF entry is allowed.  Prevents acting on stale overnight data.
    public int getBearEntryPersistenceMinutes() {
        return getIntProperty("BEAR_ENTRY_PERSISTENCE_MINUTES", 30);
    }
    // Minimum regime-detector confidence (0–1) to act on a regime signal.
    // Below this threshold the bot falls back to RANGE_BOUND for safety.
    public double getMinRegimeConfidence() {
        return getDoubleProperty("REGIME_MIN_CONFIDENCE", 0.60);
    }

    // Equity-curve circuit breaker
    public boolean isCircuitBreakerEnabled() {
        return getBooleanProperty("CIRCUIT_BREAKER_ENABLED", true);
    }
    public int getCircuitBreakerConsecutiveLosses() {
        return getIntProperty("CIRCUIT_BREAKER_CONSECUTIVE_LOSSES", 3);
    }
    public double getCircuitBreakerSessionDrawdownPercent() {
        return getDoubleProperty("CIRCUIT_BREAKER_SESSION_DRAWDOWN_PERCENT", 5.0);
    }

    // ── Intraday Scalp Strategy ──────────────────────────────────────────────
    public boolean isScalpStrategyEnabled() {
        return getBooleanProperty("SCALP_STRATEGY_ENABLED", true);
    }
    public double getScalpStopLossPercent() {
        return getDoubleProperty("SCALP_STOP_LOSS_PERCENT", 0.35);
    }
    public double getScalpTakeProfitPercent() {
        return getDoubleProperty("SCALP_TAKE_PROFIT_PERCENT", 0.70);
    }
    // 2026-11-10: scalp's RSI/VWAP/volume entry is a momentum-continuation signal, which is
    // structurally the wrong kind of signal for a non-trending market -- confirmed across scalp's
    // entire live history (Aug/Oct/Nov, 3 separate calendar clusters): WEAK_BULL 42.6% WR/+$1.79
    // (68 trades), STRONG_BULL 60% WR/+$1.29 (5 trades), RANGE_BOUND 21.4% WR/-$4.82 (14 trades).
    // The Oct 1 disable and the Nov 10 "huge loss" investigation both trace to RANGE_BOUND
    // clusters specifically, not a general scalp problem. See decision_log.md for the full analysis.
    public boolean isScalpRangeBoundDisabled() {
        return getBooleanProperty("SCALP_RANGE_BOUND_DISABLED", false);
    }
    // ---- Volatility-aware scalp stop (2026-10-01) ----
    // The flat SCALP_STOP_LOSS_PERCENT sits INSIDE a single normal 15-min bar's own noise for most
    // scalp-eligible symbols (confirmed from real bar data: META/AMD/TSLA/URA/NVDA/XOP/MSFT/AAPL/XLE
    // all had a stop-to-median-bar-range ratio <= 1.03x) — the stop gets clipped by ordinary chop,
    // not a wrong directional call. When enabled, the stop (and TP, same R:R) floors at
    // SCALP_VOLATILITY_STOP_MULTIPLIER x the symbol's own recent median 15-min bar range instead of
    // a one-size-fits-all percent.
    public boolean isScalpVolatilityAwareStopEnabled() {
        return getBooleanProperty("SCALP_VOLATILITY_AWARE_STOP_ENABLED", false);
    }
    public double getScalpVolatilityStopMultiplier() {
        return getDoubleProperty("SCALP_VOLATILITY_STOP_MULTIPLIER", 1.4);
    }
    public int getScalpVolatilityStopLookbackBars() {
        return getIntProperty("SCALP_VOLATILITY_STOP_LOOKBACK_BARS", 20);
    }
    // ---- MTF Direct Buy confidence threshold (2026-10-01) ----
    // Was hardcoded 0.7 in StrategyManager; made configurable so it can be swept on the gated
    // backtest harness (MTF Direct Buy's own losses since Sep 21 are dominated by time_decay —
    // low-conviction entries that just drift flat for an hour — not wrong-direction stop-outs,
    // unlike scalp's noise problem; raising the confidence bar is the candidate fix for THAT).
    public double getMtfDirectBuyConfidenceThreshold() {
        return getDoubleProperty("MTF_DIRECT_BUY_CONFIDENCE_THRESHOLD", 0.70);
    }

    // ---- Scalp noise filter (2026-10-01) ----
    // Alternative to the widen-the-stop approach above, which backtested worse (dilutes whatever
    // quick-capture edge scalp has at least as much as it removes noise-driven stop-outs).
    // Declines the trade outright when the symbol's own median 15-min bar range already leaves
    // the flat stop with less than SCALP_NOISE_FILTER_MIN_RATIO x breathing room.
    public boolean isScalpNoiseFilterEnabled() {
        return getBooleanProperty("SCALP_NOISE_FILTER_ENABLED", false);
    }
    public double getScalpNoiseFilterMinRatio() {
        return getDoubleProperty("SCALP_NOISE_FILTER_MIN_RATIO", 1.3);
    }
    public int getScalpMaxDailyTrades() {
        return getIntProperty("SCALP_MAX_DAILY_TRADES", 4);
    }
    public double getScalpRsiBuyMin() {
        return getDoubleProperty("SCALP_RSI_MIN", 45.0);
    }
    public double getScalpRsiBuyMax() {
        return getDoubleProperty("SCALP_RSI_MAX", 58.0);
    }
    public double getScalpVolumeMultiplier() {
        return getDoubleProperty("SCALP_VOLUME_MULTIPLIER", 1.1);
    }
    // Scalp is designed around a minutes-scale timeframe (tight 0.25-0.35%/0.40-0.70% SL/TP),
    // but had no exit of its own beyond the general MAX_HOLD_TIME_HOURS (4h) absolute cap and
    // EOD flatten — added 2026-09-03 after a live scalp position rode 89 minutes without
    // resolving and was only caught by EOD, not by any scalp-appropriate timeout. Flat-position
    // time-decay (TimeDecayExitManager) deliberately excludes scalp positions since its 1h/1.5h
    // scale doesn't fit scalp's much faster intended cadence — this is the scalp-sized equivalent.
    public int getScalpMaxHoldMinutes() {
        return getIntProperty("SCALP_MAX_HOLD_MINUTES", 45);
    }

    /** High-liquidity symbols always scanned for scalp every cycle, regardless of main batch rotation. */
    public java.util.List<String> getScalpSymbols() {
        String raw = getProperty("SCALP_SYMBOLS", "SPY,QQQ,IWM,NVDA,AAPL,META,MSFT,AMD,TSLA");
        return java.util.Arrays.stream(raw.split(","))
            .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}

