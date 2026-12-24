package com.trading.bot;

import com.trading.ai.AnomalyDetector;
import com.trading.ai.RiskPredictor;
import com.trading.ai.SentimentAnalyzer;
import com.trading.ai.SignalPredictor;
import com.trading.analysis.MarketAnalyzer;
import com.trading.api.*;
import com.trading.autonomous.ConfigSelfHealer;
import com.trading.autonomous.ErrorDetector;
import com.trading.config.Config;
import com.trading.dashboard.DashboardServer;
import com.trading.filters.MarketHoursFilter;
import com.trading.filters.VolatilityFilter;
import com.trading.metrics.MetricsService;
import com.trading.persistence.TradeDatabase;
import com.trading.portfolio.ProfileManager;
import com.trading.protection.PDTProtection;
import com.trading.strategy.StrategyManager;
import com.trading.strategy.TradingProfile;
import com.trading.testing.TestModeSimulator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs the trading bot on Alpaca — the only broker this bot connects to.
 *
 * <p>Activation: set the {@code BROKERS} environment variable, e.g. {@code BROKERS=alpaca:100}
 * (the percentage is the fraction of the Alpaca account's own equity to allocate to the bot).
 * The loop below is written generically over an allocation map for historical reasons — it
 * previously supported multiple simultaneous broker accounts — but {@link #createBrokerClient}
 * now only accepts {@code "alpaca"}; any other name fails fast rather than silently trading
 * somewhere unintended.
 */
public final class MultiBrokerOrchestrator {
    private static final Logger logger = LoggerFactory.getLogger(MultiBrokerOrchestrator.class);

    private static final double MIN_CAPITAL_PER_BROKER = 100.0;

    private final Config config;

    public MultiBrokerOrchestrator(Config config) {
        this.config = config;
    }

    // ── Public entry point ────────────────────────────────────────────────────

    public void run() {
        // Durable order IDs must survive redeployment. The old Cloud Run script
        // uses ephemeral local storage: continuing live there would erase
        // ambiguous order intents and permit duplicate exposure after restart.
        if (!config.isTestModeEnabled()) {
            String dataDir = System.getenv("DATA_DIR");
            if (dataDir == null || dataDir.isBlank()) {
                throw new IllegalStateException(
                    "Live execution requires persistent DATA_DIR volume for broker order intent ledger");
            }
            java.nio.file.Path durableDir = java.nio.file.Path.of(dataDir);
            if (!java.nio.file.Files.isDirectory(durableDir) ||
                !java.nio.file.Files.isWritable(durableDir)) {
                throw new IllegalStateException("Durable trading database directory is unavailable: " + dataDir);
            }
        }

        Map<String, Double> allocation = parseAllocation(config.getBrokersAllocation());
        if (allocation.isEmpty()) {
            logger.error("MultiBrokerOrchestrator: BROKERS env var is empty or invalid. "
                + "Expected format: alpaca:<percent>, e.g. alpaca:100");
            System.exit(1);
        }

        // Alpaca client kept for dashboard health checks only
        AlpacaClient alpacaDataClient = new AlpacaClient(config);

        // Shared stateless components — no market data dependency
        var marketHoursFilter  = new MarketHoursFilter(config);
        var database           = new TradeDatabase();
        var errorDetector      = new ErrorDetector();
        var configSelfHealer   = new ConfigSelfHealer(config, errorDetector, database);
        var alphaVantageClient = new com.trading.ai.AlphaVantageClient(
            config.getAlphaVantageApiKey(), config.isAlphaVantageEnabled(),
            config.getAlphaVantageCacheTTL(), config.getAlphaVantageNewsLimit(),
            config.getAlphaVantageMinRelevance());
        var finGPTClient       = new com.trading.ai.FinGPTClient(
            config.getHuggingFaceApiToken(), config.getFinGPTSentimentModel(),
            config.isFinGPTEnabled(), config.getFinGPTCacheTTL());
        var signalPredictor    = new SignalPredictor(config);
        var anomalyDetector    = new AnomalyDetector();
        var riskPredictor      = new RiskPredictor();

        TestModeSimulator testSimulator = config.isTestModeEnabled()
            ? new TestModeSimulator(config.getTestModeFrequency()) : null;

        // Build a fully isolated ProfileManager per broker
        List<BrokerEntry> entries = new ArrayList<>();
        int profileIndex = 0;
        for (Map.Entry<String, Double> e : allocation.entrySet()) {
            String brokerName  = e.getKey();
            double pctOfBroker = e.getValue();  // % of THIS broker's own balance
            double fraction    = Math.min(pctOfBroker, 100.0) / 100.0;

            // Create the broker's own execution client
            BrokerClient rawClient;
            try {
                rawClient = createBrokerClient(brokerName);
            } catch (Exception ex) {
                logger.error("MultiBrokerOrchestrator: failed to create client for {} — {}. Skipping.",
                    brokerName, ex.getMessage());
                continue;
            }

            // Fetch capital from THIS broker's own account — completely independent
            double brokerCapital = fetchBrokerCapital(rawClient, brokerName);
            double capital       = brokerCapital * fraction;

            if (capital < MIN_CAPITAL_PER_BROKER) {
                logger.warn("MultiBrokerOrchestrator: skipping {} — allocated capital ${} < minimum ${} "
                    + "(broker balance=${}, using {}%)",
                    brokerName,
                    String.format("%.2f", capital),
                    MIN_CAPITAL_PER_BROKER,
                    String.format("%.2f", brokerCapital),
                    String.format("%.0f", pctOfBroker));
                continue;
            }

            // PDT counter is synced from Alpaca's own API each cycle (daytrade_count field).
            var pdtProtection = new PDTProtection(database, config.isPDTProtectionEnabled(), brokerName);

            // Per-broker data components — each broker uses its own market data feed
            logger.info("MultiBrokerOrchestrator: [{}] using own data feed for signal generation", brokerName.toUpperCase());
            var brokerMtf        = config.isMultiTimeframeEnabled()
                ? new com.trading.analysis.MultiTimeframeAnalyzer(rawClient, config) : null;
            var brokerStrategy   = new StrategyManager(rawClient, brokerMtf, config);
            var brokerAnalyzer   = new MarketAnalyzer(rawClient);
            var brokerVolFilter  = new VolatilityFilter(rawClient);
            var brokerSentiment  = new SentimentAnalyzer(rawClient, alphaVantageClient, finGPTClient);

            var resilient = new ResilientBrokerClient(rawClient,
                MetricsService.getInstance().getRegistry());
            // All production SELLs must pass through the durable idempotency ledger.
            resilient.enableDurableSellSafety(database, brokerName);

            // Name the profile after the broker so logs are unambiguous
            TradingProfile base = profileIndex == 0
                ? TradingProfile.main(config)
                : TradingProfile.experimental(config);
            TradingProfile profile = new TradingProfile(
                brokerName.toUpperCase(),
                base.main(),  // carry the isMain flag so exit guards work regardless of display name
                base.capitalPercent(), base.takeProfitPercent(), base.stopLossPercent(),
                base.trailingStopPercent(), base.bullishSymbols(), base.bearishSymbols(),
                base.vixThreshold(), base.vixHysteresis(), base.strategyType(),
                base.minHoldTime(), base.maxHoldTime()
            );

            var manager = new ProfileManager(
                profile, capital, resilient, brokerStrategy,
                marketHoursFilter, brokerVolFilter, brokerAnalyzer,
                database, pdtProtection, config, testSimulator,
                brokerSentiment, signalPredictor, anomalyDetector, riskPredictor,
                errorDetector, configSelfHealer, brokerName
            );
            entries.add(new BrokerEntry(brokerName, manager, rawClient));
            profileIndex++;

            logger.info("MultiBrokerOrchestrator: [{}] own balance=${} → using {}% = ${}",
                brokerName.toUpperCase(),
                String.format("%.2f", brokerCapital),
                String.format("%.0f", pctOfBroker),
                String.format("%.2f", capital));
        }

        if (entries.isEmpty()) {
            logger.error("MultiBrokerOrchestrator: no valid broker entries — aborting.");
            System.exit(1);
        }

        // Dashboard — uses Alpaca for health checks and market data display
        var alpacaResilient   = new ResilientBrokerClient(alpacaDataClient,
            MetricsService.getInstance().getRegistry());
        alpacaResilient.enableDurableSellSafety(database, "alpaca");
        var dashboardAnalyzer = new MarketAnalyzer(alpacaDataClient);
        var dashboardVolFilter = new VolatilityFilter(alpacaDataClient);
        var dashboard = new DashboardServer(database,
            entries.get(0).manager().getPortfolio(),
            dashboardAnalyzer, marketHoursFilter, dashboardVolFilter, config, alpacaResilient,
            entries.get(0).manager());
        dashboard.start();
        logger.info("Dashboard available at: http://localhost:8080");

        // End-of-day fill re-pricing + persisted daily digest (+ gap alert). Read-only w.r.t. orders.
        var dailyClose = new com.trading.ops.DailyCloseJob(database, alpacaDataClient, config, "alpaca");
        com.trading.ops.DailyCloseJob.register(dailyClose);
        dailyClose.start();

        // Weekly self-validation: re-runs the real gated harness against the live symbol
        // universe/config on a schedule, flags (never disables) rolling expectancy decay.
        var weeklyValidation = new com.trading.ops.WeeklyValidationJob(database, config, "alpaca");
        com.trading.ops.WeeklyValidationJob.register(weeklyValidation);
        weeklyValidation.start();

        // ── Safety autopilot (dead-man's-switch + manual panic-stop) ──────────────────
        // This used to be wired only inside TradingBot.runMultiProfileMode(), a code path
        // that never executes once BROKERS is set (this class is the actual entry point then)
        // — so the dashboard's /api/emergency/panic button and the heartbeat watchdog were
        // both silently inert in production: TradingBot.triggerManualPanic() checked
        // "emergencyProtocol != null", found null, and returned an error instead of flattening
        // positions. Wiring it here, in the code path that's actually live, fixes that.
        // Emergency flatten-all is Alpaca-only by design (EmergencyProtocol's own doc comment),
        // which matches this bot's Alpaca-only deployment.
        var emergencyProtocol = new com.trading.protection.EmergencyProtocol(alpacaResilient);
        var heartbeatMonitor = new com.trading.protection.HeartbeatMonitor();

        // Email alerting for CRITICAL events (emergency trigger, recurring heartbeat failure) --
        // no-ops silently until EMAIL_ADDRESS/EMAIL_PASSWORD (a Gmail address + App Password) are
        // set as Fly secrets. Sends to itself -- this is the operator's own alert inbox.
        TradingBot.installEmailAlerter(new com.trading.notifications.EmailNotifier(
            config.getEmailAddress(), config.getEmailPassword(),
            config.getEmailSmtpHost(), config.getEmailSmtpPort()));
        // Persists heartbeat pause/resume events so a quiet day (Nov 16 2026: near-zero blocked-
        // entries, no deploy, no restart, no VIX spike -- see decision_log.md) can be diagnosed
        // after the fact instead of only being visible in Fly's ~40-minute log buffer.
        TradingBot.installEventLogger(database);
        heartbeatMonitor.registerComponent("Main Loop", java.time.Duration.ofSeconds(300));
        heartbeatMonitor.registerComponent("API Connection", java.time.Duration.ofSeconds(300));
        for (BrokerEntry entry : entries) {
            heartbeatMonitor.registerComponent("Profile-" + entry.manager().getProfile().name(),
                java.time.Duration.ofSeconds(300));
        }
        TradingBot.installSafetyAutopilot(heartbeatMonitor, emergencyProtocol);
        Thread.ofVirtual().name("safety-autopilot").start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    heartbeatMonitor.checkHealth();
                    TradingBot.beat("Main Loop");
                    TradingBot.beat("API Connection");
                    Thread.sleep(java.time.Duration.ofSeconds(30));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });
        logger.info("✅ Safety Autopilot initialized (Dead Man's Switch Active) — panic-stop is live");

        // Shutdown hook — stops all broker managers gracefully
        Runtime.getRuntime().addShutdownHook(Thread.ofVirtual().unstarted(() -> {
            logger.info("MultiBrokerOrchestrator: shutdown signal — stopping all brokers");
            entries.forEach(en -> en.manager().stop());
        }));

        // Launch a virtual thread per broker, staggered by 10 s each to avoid API collisions
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            final BrokerEntry entry = entries.get(i);
            final long delayMs = (long) i * 10_000;
            Thread t = Thread.ofVirtual()
                .name("broker-" + entry.brokerName())
                .start(() -> {
                    if (delayMs > 0) {
                        try {
                            logger.info("MultiBrokerOrchestrator: {} starting in {}s…",
                                entry.brokerName(), delayMs / 1000);
                            Thread.sleep(delayMs);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    logger.info("MultiBrokerOrchestrator: [{}] trading thread started", entry.brokerName());
                    entry.manager().run();
                });
            threads.add(t);
        }

        // Read-only observer on its own thread. No client, database or trading callback.
        Thread observation = null;
        Thread pricing = null;
        if (entries.size() == 1 && "alpaca".equalsIgnoreCase(entries.get(0).brokerName())) {
            var profile = entries.get(0).manager();
            try {
                if (testSimulator==null && entries.get(0).rawClient() instanceof AlpacaClient alpaca)
                    pricing = profile.startRotationFeed(alpaca);
                observation = com.trading.portfolio.RotationSession.start(
                        profile::cachedObservationClose, profile::getLatestTargetSymbolsSnapshot,
                        symbol -> ProfileManager.recentScanPrice(symbol).map(b ->
                                new com.trading.portfolio.RotationSession.Minute(
                                        b.timestamp(),b.open(),b.high(),b.low(),b.close(),b.volume())),
                        coverage -> logger.info("Release C observation {}",coverage),
                        () -> logger.warn("Release C observation incomplete"));
                logger.info("Release C cache observer started");
            } catch (RuntimeException unavailable) {
                logger.warn("Release C observer unavailable");
            }
        }
        for (Thread t : threads) {
            try {
                t.join();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        if (observation != null) observation.interrupt();
        if (pricing != null) pricing.interrupt();
        logger.info("MultiBrokerOrchestrator: all broker threads exited");
    }

    // ── BrokerClient factory ──────────────────────────────────────────────────

    /** Alpaca-only by design. Fails fast on anything else rather than silently defaulting to Alpaca. */
    private BrokerClient createBrokerClient(String brokerName) {
        if (!"alpaca".equalsIgnoreCase(brokerName)) {
            throw new IllegalArgumentException(
                "Unsupported broker '" + brokerName + "' — this bot only trades via Alpaca. "
                + "Set BROKERS=alpaca:<percent>.");
        }
        return new AlpacaClient(config);
    }

    // ── Capital helpers ───────────────────────────────────────────────────────

    /**
     * Fetches the account equity from a specific broker's own account.
     * Falls back to the config initial capital if the API call fails.
     * Capital is NEVER shared or borrowed from another broker's account.
     */
    static double fetchBrokerCapital(BrokerClient client, String brokerName) {
        try {
            var account = client.getAccount();
            double equity = account.path("equity").asDouble(0);
            if (equity > 0) {
                logger.info("MultiBrokerOrchestrator: [{}] live account equity = ${}",
                    brokerName, String.format("%.2f", equity));
                return equity;
            }
            // Some brokers report cash rather than equity
            double cash = account.path("cash").asDouble(0);
            if (cash > 0) {
                logger.info("MultiBrokerOrchestrator: [{}] live cash balance = ${}",
                    brokerName, String.format("%.2f", cash));
                return cash;
            }
        } catch (Exception e) {
            logger.warn("MultiBrokerOrchestrator: [{}] could not fetch account balance: {}",
                brokerName, e.getMessage());
        }
        // Last resort: use configured initial capital per broker
        double fallback = getConfigCapital(brokerName);
        logger.warn("MultiBrokerOrchestrator: [{}] using config fallback capital = ${}", brokerName, fallback);
        return fallback;
    }

    /**
     * Returns the Alpaca initial capital override from config/env (ALPACA_INITIAL_CAPITAL),
     * falling back to the global INITIAL_CAPITAL.
     */
    private static double getConfigCapital(String brokerName) {
        String envKey = brokerName.toUpperCase() + "_INITIAL_CAPITAL";
        String val = System.getenv(envKey);
        if (val != null && !val.isBlank()) {
            try {
                return Double.parseDouble(val);
            } catch (NumberFormatException ignored) {}
        }
        // Fall back to global config initial capital (static, no Config instance here)
        String global = System.getenv("INITIAL_CAPITAL");
        if (global != null && !global.isBlank()) {
            try {
                return Double.parseDouble(global);
            } catch (NumberFormatException ignored) {}
        }
        return 1000.0;  // absolute last resort
    }

    /**
     * Parses "name:percent" pairs, e.g. "alpaca:100" → {"alpaca":100.0}. Generic string
     * parsing — accepts any name here; {@link #createBrokerClient} is what actually
     * enforces Alpaca-only.
     *
     * The value is the <em>percentage of that broker's own account balance</em> to use.
     * Accepts values 1–100 (inclusive). Returns empty map on parse failure.
     */
    static Map<String, Double> parseAllocation(String allocationStr) {
        Map<String, Double> result = new LinkedHashMap<>();
        if (allocationStr == null || allocationStr.isBlank()) return result;
        for (String part : allocationStr.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) continue;
            String[] kv = trimmed.split(":", 2);
            if (kv.length != 2) {
                logger.warn("MultiBrokerOrchestrator: invalid broker entry '{}' — expected 'name:percent'", trimmed);
                continue;
            }
            String name = kv[0].trim().toLowerCase();
            try {
                double pct = Double.parseDouble(kv[1].trim());
                if (pct <= 0 || pct > 100) {
                    logger.warn("MultiBrokerOrchestrator: broker '{}' percent {} out of range (1–100), skipping",
                        name, pct);
                    continue;
                }
                result.put(name, pct);
            } catch (NumberFormatException nfe) {
                logger.warn("MultiBrokerOrchestrator: cannot parse percent for '{}': {}", name, kv[1]);
            }
        }
        return result;
    }

    // ── Internal record ───────────────────────────────────────────────────────

    private record BrokerEntry(String brokerName, ProfileManager manager, BrokerClient rawClient) {}
}
