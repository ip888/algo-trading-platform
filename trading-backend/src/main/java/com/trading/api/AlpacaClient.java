package com.trading.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.trading.api.model.Bar;
import com.trading.api.model.BracketOrderResult;
import com.trading.api.model.Position;
import com.trading.config.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Modern HTTP client for Alpaca Markets API.
 * Uses Jackson for JSON parsing and proper logging.
 */
public final class AlpacaClient implements BrokerClient {
    private static final Logger logger = LoggerFactory.getLogger(AlpacaClient.class);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    static final BrokerMutationBarrier MUTATIONS = new BrokerMutationBarrier();
    
    private final HttpClient httpClient;
    private final Config config;
    private final ObjectMapper objectMapper;
    private final RateLimiter rateLimiter;

    public AlpacaClient(Config config) {
        this(config, HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build());
    }

    AlpacaClient(Config config, HttpClient httpClient) {
        this.config = config;
        this.httpClient = java.util.Objects.requireNonNull(httpClient);
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule());
        
        // Initialize rate limiter
        long delayMs = config.getApiRequestDelayMs();
        boolean adaptive = config.isAdaptiveRateLimitEnabled();
        this.rateLimiter = new RateLimiter(delayMs, adaptive);
                
        logger.info("AlpacaClient initialized for {} with rate limiting: {}ms", 
            config.baseUrl(), delayMs);
    }

    public JsonNode getAccount() throws Exception {
        logger.debug("Fetching account information");
        var response = sendRequest(config.baseUrl() + "/v2/account", "GET");
        return objectMapper.readTree(response);
    }

    /**
     * Validate that the account is ready for trading.
     * Checks account status, trading blocks, and equity.
     * 
     * @return true if account is ready to trade, false otherwise
     */
    public boolean validateAccountForTrading() {
        try {
            var account = getAccount();
            
            // Check account status
            String status = account.get("status").asText();
            if (!"ACTIVE".equals(status)) {
                logger.error("Account status is not ACTIVE: {}", status);
                return false;
            }
            
            // Check if trading is blocked
            boolean tradingBlocked = account.get("trading_blocked").asBoolean(false);
            if (tradingBlocked) {
                logger.error("Trading is blocked on this account");
                return false;
            }
            
            // Check if account transfers are blocked (indicates account issues)
            boolean transfersBlocked = account.get("account_blocked").asBoolean(false);
            if (transfersBlocked) {
                logger.warn("Account has restrictions (account_blocked=true)");
            }
            
            // Get account equity
            double equity = account.get("equity").asDouble(0);
            logger.info("Account validated - Status: {}, Equity: ${}", status, String.format("%.2f", equity));
            
            // Check if account is flagged as pattern day trader
            boolean isPatternDayTrader = account.get("pattern_day_trader").asBoolean(false);
            if (isPatternDayTrader) {
                logger.warn("Account is flagged as Pattern Day Trader - need $25,000 minimum equity");
                if (equity < 25000) {
                    logger.error("PDT account has insufficient equity: ${} (need $25,000)", String.format("%.2f", equity));
                    return false;
                }
            }
            
            return true;
            
        } catch (Exception e) {
            logger.error("Failed to validate account: {}", e.getMessage());
            return false;
        }
    }

    public JsonNode getClock() throws Exception {
        var response = sendRequest(config.baseUrl() + "/v2/clock", "GET");
        return objectMapper.readTree(response);
    }

    @Override
    public JsonNode getMarketCalendar(LocalDate date) throws Exception {
        var response = sendRequest(config.baseUrl() + "/v2/calendar?start=" + date + "&end=" + date, "GET");
        return objectMapper.readTree(response);
    }

    public Optional<Position> getPosition(String symbol) {
        try {
            logger.debug("Fetching position for {}", symbol);
            var response = sendRequest(config.baseUrl() + "/v2/positions/" + symbol, "GET");
            var position = objectMapper.readValue(response, Position.class);
            return Optional.of(position);
        } catch (Exception e) {
            // Only an explicit Alpaca 404 means the symbol is not held.
            // Timeouts, 5xx, authentication errors and malformed JSON are UNKNOWN.
            if (e.getMessage() != null && e.getMessage().startsWith("API Request failed: 404 -")) {
                return Optional.empty();
            }
            throw new IllegalStateException("Cannot verify broker position " + symbol, e);
        }
    }

    public List<Position> getPositions() throws Exception {
        logger.debug("Fetching all open positions");
        var response = sendRequest(config.baseUrl() + "/v2/positions", "GET");
        var root = objectMapper.readTree(response);
        
        if (root == null || !root.isArray()) {
            throw new IllegalStateException("Malformed broker positions response");
        }
        var positions = new ArrayList<Position>();
        if (root.isArray()) {
            for (var node : root) {
                positions.add(objectMapper.treeToValue(node, Position.class));
            }
        }
        return positions;
    }

    public Optional<Bar> getLatestBar(String symbol) {
        try {
            String url = "https://data.alpaca.markets/v2/stocks/" + symbol + "/bars/latest";

            String response = sendRequest(url, "GET");
            JsonNode root = objectMapper.readTree(response);

            if (root != null && root.has("bar")) {
                return Optional.of(objectMapper.treeToValue(root.get("bar"), Bar.class));
            }
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("404")) {
                logger.debug("Latest bar not found for {}: {}", symbol, e.getMessage());
            } else {
                logger.error("Failed to get latest bar for {}", symbol, e);
            }
        }
        return Optional.empty();
    }
    
    public JsonNode getOpenOrders(String symbol) {
        try {
            // Null symbol means ALL open orders (panic / broker-wide reconciliation).
            // Never assume a truncated page proves the order book is empty.
            var url = config.baseUrl() + "/v2/orders?status=open&limit=500";
            if (symbol != null && !symbol.isBlank()) {
                url += "&symbols=" + java.net.URLEncoder.encode(symbol, java.nio.charset.StandardCharsets.UTF_8);
            }
            var orders = objectMapper.readTree(sendRequest(url, "GET"));
            if (orders == null || !orders.isArray() || orders.size() >= 500) {
                throw new IllegalStateException("Open-order response invalid or potentially truncated");
            }
            return orders;
        } catch (Exception e) {
            // Never interpret an API outage as "no open orders": callers may otherwise
            // submit duplicate entries or cancel/recreate active protective orders.
            logger.error("Failed to get open orders for {}", symbol, e);
            throw new IllegalStateException("Cannot establish open-order state for " + symbol, e);
        }
    }
    
    /**
     * Get recent news articles for a symbol.
     * Uses Alpaca News API for sentiment analysis.
     */
    public JsonNode getNews(String symbol, int limit) {
        try {
            // Use data API base URL for news
            String url = "https://data.alpaca.markets/v1beta1/news?symbols=" + symbol + "&limit=" + limit;
            return objectMapper.readTree(sendRequest(url, "GET"));
        } catch (Exception e) {
            logger.error("Failed to get news for {}", symbol, e);
            return objectMapper.createArrayNode();
        }
    }

    public JsonNode getRecentOrders(String symbol) {
        try {
            // Get last 5 orders (open, closed, rejected)
            var url = config.baseUrl() + "/v2/orders?status=all&limit=5&symbols=" + symbol;
            var response = sendRequest(url, "GET");
            return objectMapper.readTree(response);
        } catch (Exception e) {
            logger.error("Failed to get recent orders for {}", symbol, e);
            return objectMapper.createArrayNode();
        }
    }

    /**
     * Get order history for diagnostics. Returns up to 50 recent orders for a symbol,
     * or all symbols if symbol is null.
     */
    public JsonNode getOrderHistory(String symbol, int limit) {
        try {
            var url = config.baseUrl() + "/v2/orders?status=all&limit=" + limit + "&direction=desc";
            if (symbol != null && !symbol.isEmpty()) {
                url += "&symbols=" + symbol;
            }
            var response = sendRequest(url, "GET");
            return objectMapper.readTree(response);
        } catch (Exception e) {
            // Unknown history is not equivalent to an empty history. New-entry
            // reconciliation must fail closed when the broker cannot be queried.
            logger.error("Failed to get order history", e);
            throw new IllegalStateException("Broker order history unavailable", e);
        }
    }

    /**
     * Get account activities (fills, dividends, etc.) for diagnostics.
     */
    public JsonNode getAccountActivities(String activityType, int limit) {
        try {
            var url = config.baseUrl() + "/v2/account/activities/" + activityType + "?direction=desc&page_size=" + limit;
            var response = sendRequest(url, "GET");
            var activities = objectMapper.readTree(response);
            if (activities == null || !activities.isArray()) {
                throw new IllegalArgumentException("Expected an array of broker activities");
            }
            return activities;
        } catch (Exception e) {
            throw new IllegalStateException("Broker account activities unavailable", e);
        }
    }

    /** One historical IEX quote strictly before submission. The endpoint's end is inclusive. */
    public JsonNode historicalEtfQuote(String symbol, java.time.Instant submitted) throws Exception {
        if (!com.trading.strategy.EtfEconomics.inUniverse(symbol))
            throw new IllegalArgumentException("Outside calibration universe");
        return objectMapper.readTree(sendRequest("https://data.alpaca.markets/v2/stocks/quotes?symbols="
                + symbol + "&feed=iex&sort=desc&limit=1&asof=-&start=" + submitted.minusSeconds(5)
                + "&end=" + submitted.minusNanos(1), "GET"));
    }

    // Used only to establish a missing baseline during a paused, flat deployment.
    // "after" is exclusive. Include midnight and reject even cancelled orders or cash movements.
    public boolean verifiedIdleDay(LocalDate day, JsonNode initial) throws Exception {
        String after = day.atStartOfDay(java.time.ZoneId.of("America/New_York"))
                .toInstant().minusSeconds(1).toString();
        if (!getPositions().isEmpty() || !getOpenOrders(null).isEmpty()) return false;
        var orders = objectMapper.readTree(sendRequest(config.baseUrl()
                + "/v2/orders?status=all&limit=1&after=" + after, "GET"));
        var activities = objectMapper.readTree(sendRequest(config.baseUrl()
                + "/v2/account/activities?page_size=1&after=" + after, "GET"));
        return idleEvidence(initial, getAccount(), orders, activities);
    }

    static boolean idleEvidence(JsonNode initial, JsonNode current, JsonNode orders, JsonNode activities) {
        if (orders == null || !orders.isArray() || !orders.isEmpty()
                || activities == null || !activities.isArray() || !activities.isEmpty()
                || initial == null || current == null || !initial.path("id").isTextual()
                || initial.path("id").asText().isBlank() || !initial.path("id").equals(current.path("id"))) return false;
        try {
            var baseline = new java.math.BigDecimal(initial.path("last_equity").asText());
            if (baseline.signum() <= 0) return false;
            for (var sample : List.of(initial, current)) {
                if (!"ACTIVE".equals(sample.path("status").asText())
                        || !sample.path("account_blocked").isBoolean() || sample.path("account_blocked").booleanValue()
                        || !sample.path("trading_blocked").isBoolean() || sample.path("trading_blocked").booleanValue()) return false;
                for (String key : List.of("last_equity", "equity", "cash")) {
                    if (baseline.compareTo(new java.math.BigDecimal(sample.path(key).asText())) != 0) return false;
                }
            }
            return true;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    public void cancelOrder(String orderId) {
        try {
            logger.info("Canceling order {}", orderId);
            sendRequest(config.baseUrl() + "/v2/orders/" + orderId, "DELETE");
        } catch (Exception e) {
            logger.error("Failed to cancel order {}", orderId, e);
            throw new RuntimeException("Order cancellation failed", e);
        }
    }

    /**
     * Cancel all open orders.
     */
    public void cancelAllOrders() {
        try {
            logger.info("Canceling ALL open orders");
            sendRequest(config.baseUrl() + "/v2/orders", "DELETE");
        } catch (Exception e) {
            logger.error("Failed to cancel all orders", e);
            throw new RuntimeException("Cancel all orders failed", e);
        }
    }

    public void placeOrder(String symbol, double qty, String side, String type, String timeInForce, Double limitPrice) {
        try {
            var order = objectMapper.createObjectNode()
                .put("symbol", symbol)
                .put("qty", String.format("%.9f", qty)) // Use 9 decimal places for fractional shares
                .put("side", side)
                .put("type", type)
                .put("time_in_force", timeInForce);
            
            if (limitPrice != null) {
                // Alpaca rejects limit_price on pure stop orders — use placeNativeStopOrder() for stops
                if ("stop".equals(type)) {
                    logger.error("BUG: placeOrder called with type=stop and limitPrice={} — use placeNativeStopOrder instead", limitPrice);
                    throw new IllegalArgumentException("stop orders must not include limit_price — use placeNativeStopOrder()");
                }
                order.put("limit_price", String.format("%.2f", limitPrice));
            }

            // Extended hours support (only for limit orders)
            if (config.isExtendedHoursEnabled() && "limit".equals(type)) {
                order.put("extended_hours", true);
            }

            var body = objectMapper.writeValueAsString(order);
            logger.info("Placing order: {}", body);
            sendRequest(config.baseUrl() + "/v2/orders", "POST", body);
        } catch (Exception e) {
            logger.error("Failed to place order", e);
            throw new RuntimeException("Order placement failed", e);
        }
    }

    @Override
    public void placeOrderTracked(String symbol, double qty, String side, String type,
                                  String timeInForce, Double limitPrice, String clientOrderId) {
        placeOrderTrackedBefore(symbol, qty, side, type, timeInForce, limitPrice, clientOrderId, null, java.time.Clock.systemUTC());
    }

    void placeOrderTrackedBefore(String symbol, double qty, String side, String type,
            String timeInForce, Double limitPrice, String clientOrderId, java.time.Instant deadline, java.time.Clock clock) {
        if (clientOrderId == null || !clientOrderId.matches("[A-Za-z0-9_-]{1,48}") ||
            !Double.isFinite(qty) || qty <= 0) {
            throw new IllegalArgumentException("Invalid tracked order id or quantity");
        }
        try {
            var order = objectMapper.createObjectNode()
                .put("client_order_id", clientOrderId)
                .put("symbol", symbol)
                .put("qty", String.format(java.util.Locale.ROOT, "%.9f", qty))
                .put("side", side)
                .put("type", type)
                .put("time_in_force", timeInForce);
            if (limitPrice != null) {
                if ("stop".equals(type)) throw new IllegalArgumentException("Stop needs stop_price, not limit_price");
                order.put("limit_price", String.format(java.util.Locale.ROOT, "%.2f", limitPrice));
            }
            if (config.isExtendedHoursEnabled() && "limit".equals(type)) {
                order.put("extended_hours", true);
            }
            sendRequest(config.baseUrl() + "/v2/orders", "POST", objectMapper.writeValueAsString(order), deadline, clock);
        } catch (TransportDeadlineElapsed beforeSend) {
            throw beforeSend;
        } catch (Exception e) {
            throw new IllegalStateException("Tracked broker order unconfirmed: " + clientOrderId, e);
        }
    }

    /**
     * Replace an existing order with updated parameters.
     * Useful for trailing stops or adjusting limit prices.
     */
    @Override
    public JsonNode latestExitQuote(String symbol) {
        if (!symbol.matches("[A-Z][A-Z0-9.-]{0,15}")) throw new IllegalArgumentException("Invalid quote symbol");
        try {
            return objectMapper.readTree(sendRequest("https://data.alpaca.markets/v2/stocks/" + symbol
                    + "/quotes/latest?feed=iex", "GET"));
        } catch (Exception failure) {
            throw new IllegalStateException("Latest exit quote unavailable", failure);
        }
    }

    @Override
    public JsonNode amendExitLimit(String orderId, String clientId, java.math.BigDecimal price) {
        return amendExitLimitBefore(orderId, clientId, price, null, java.time.Clock.systemUTC());
    }

    JsonNode amendExitLimitBefore(String orderId, String clientId, java.math.BigDecimal price,
            java.time.Instant deadline, java.time.Clock clock) {
        if (!orderId.matches("[A-Za-z0-9-]{1,64}") || !clientId.matches("[A-Za-z0-9_-]{1,48}")
                || price.signum() <= 0) throw new IllegalArgumentException("Invalid exit amendment");
        try {
            var patch = objectMapper.createObjectNode().put("client_order_id", clientId)
                    .put("limit_price", price.toPlainString());
            return objectMapper.readTree(sendRequest(config.baseUrl() + "/v2/orders/" + orderId,
                    "PATCH", objectMapper.writeValueAsString(patch), deadline, clock));
        } catch (TransportDeadlineElapsed beforeSend) {
            throw beforeSend;
        } catch (Exception failure) {
            throw new IllegalStateException("Exit amendment outcome unknown", failure);
        }
    }

    public void replaceOrder(String orderId, Double qty, Double limitPrice, Double stopPrice) {
        try {
            var params = objectMapper.createObjectNode();
            
            if (qty != null) {
                params.put("qty", String.format(java.util.Locale.ROOT, "%.9f", qty));
            }
            if (limitPrice != null) {
                params.put("limit_price", String.format(java.util.Locale.ROOT, "%.2f", limitPrice));
            }
            if (stopPrice != null) {
                params.put("stop_price", String.format(java.util.Locale.ROOT, "%.2f", stopPrice));
            }

            var body = objectMapper.writeValueAsString(params);
            logger.info("Replacing order {}: {}", orderId, body);
            sendRequest(config.baseUrl() + "/v2/orders/" + orderId, "PATCH", body);
        } catch (Exception e) {
            logger.error("Failed to replace order {}", orderId, e);
            throw new RuntimeException("Order replacement failed", e);
        }
    }

    /**
     * Place a standalone GTC stop-market sell order.
     * Used for fractional positions that cannot use bracket orders because Alpaca
     * does not support bracket orders for fractional shares.
     * A GTC stop order survives bot restarts and provides crash-safe protection.
     *
     * @param symbol  Stock ticker
     * @param qty     Quantity to sell
     * @param stopPrice  Price that triggers the market sell
     */
    public void placeNativeStopOrder(String symbol, double qty, double stopPrice) throws Exception {
        // Alpaca rejects GTC for fractional quantities ("fractional orders must be DAY orders").
        // Since EOD_EXIT_ENABLED closes positions by 15:30, a DAY stop provides full session protection.
        boolean isFractional = (qty % 1.0) != 0.0;
        String tif = isFractional ? "day" : "gtc";
        var order = objectMapper.createObjectNode()
            .put("symbol", symbol)
            .put("qty", String.format(java.util.Locale.ROOT, "%.9f", qty))
            .put("side", "sell")
            .put("type", "stop")
            .put("time_in_force", tif)
            .put("stop_price", String.format(java.util.Locale.ROOT, "%.2f", stopPrice));

        var body = objectMapper.writeValueAsString(order);
        logger.info("Placing native {} stop-loss order: symbol={} qty={} stopPrice={}",
            tif.toUpperCase(), symbol, qty, stopPrice);
        sendRequest(config.baseUrl() + "/v2/orders", "POST", body);
    }

    public void placeTrailingStopOrder(String symbol, double qty, String side, double trailPercent) {
        try {
            var order = objectMapper.createObjectNode()
                .put("symbol", symbol)
                .put("qty", String.format("%.9f", qty))
                .put("side", side)
                .put("type", "trailing_stop")
                .put("time_in_force", "gtc")
                .put("trail_percent", String.format("%.1f", trailPercent));

            var body = objectMapper.writeValueAsString(order);
            logger.info("Placing trailing stop order: {}", body);
            sendRequest(config.baseUrl() + "/v2/orders", "POST", body);
        } catch (Exception e) {
            logger.error("Failed to place trailing stop order", e);
            throw new RuntimeException("Trailing stop order placement failed", e);
        }
    }

    /**
     * Submit a whole-share bracket with the caller's durable client order ID.
     * Never retry here; a timeout may occur after Alpaca accepted the order.
     */
    @Override
    public BracketOrderResult placeBracketOrderTracked(String symbol, double qty, String side,
            double takeProfitPrice, double stopLossPrice, Double stopLossLimitPrice,
            Double limitPrice, String clientOrderId) {
        if (clientOrderId == null || !clientOrderId.matches("[A-Za-z0-9_-]{1,48}")) {
            throw new IllegalArgumentException("Invalid client_order_id");
        }
        if (!Double.isFinite(qty) || qty <= 0 || Math.abs(qty - Math.rint(qty)) > 0.0000001) {
            throw new IllegalArgumentException("Tracked bracket requires positive whole-share quantity");
        }
        try {
            var order = objectMapper.createObjectNode()
                .put("client_order_id", clientOrderId)
                .put("symbol", symbol)
                .put("qty", String.format(java.util.Locale.ROOT, "%.0f", qty))
                .put("side", side)
                .put("type", limitPrice == null ? "market" : "limit")
                .put("time_in_force", "gtc")
                .put("order_class", "bracket");
            order.set("take_profit", objectMapper.createObjectNode().put(
                "limit_price", String.format(java.util.Locale.ROOT, "%.2f", takeProfitPrice)));
            var stop = objectMapper.createObjectNode().put(
                "stop_price", String.format(java.util.Locale.ROOT, "%.2f", stopLossPrice));
            if (stopLossLimitPrice != null) stop.put("limit_price", String.format(java.util.Locale.ROOT, "%.2f", stopLossLimitPrice));
            order.set("stop_loss", stop);
            if (limitPrice != null) order.put("limit_price", String.format(java.util.Locale.ROOT, "%.2f", limitPrice));
            sendRequest(config.baseUrl() + "/v2/orders", "POST", objectMapper.writeValueAsString(order));
            return BracketOrderResult.withBracket(symbol, qty);
        } catch (Exception e) {
            logger.error("Tracked bracket order {} failed or is unconfirmed; broker lookup required", clientOrderId, e);
            return BracketOrderResult.failed(symbol, qty, "Broker submission not confirmed: " + e.getMessage());
        }
    }

    @Override
    public JsonNode getOrderById(String orderId) {
        if (orderId == null || !orderId.matches("[A-Za-z0-9-]{1,64}")) {
            throw new IllegalArgumentException("Invalid broker order ID");
        }
        try {
            var order=objectMapper.readTree(sendRequest(config.baseUrl() + "/v2/orders/"
                + java.net.URLEncoder.encode(orderId, java.nio.charset.StandardCharsets.UTF_8) + "?nested=true", "GET"));
            if(order==null || !order.isObject() || !orderId.equals(order.path("id").asText(""))) {
                throw new IllegalStateException("Broker order identity mismatch");
            }
            return order;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot establish terminal status for order " + orderId, e);
        }
    }

    @Override
    public JsonNode getOrderByClientOrderId(String clientOrderId) {
        if (clientOrderId == null || !clientOrderId.matches("[A-Za-z0-9_-]{1,48}")) {
            throw new IllegalArgumentException("Invalid client_order_id");
        }
        try {
            String url = config.baseUrl() + "/v2/orders:by_client_order_id?client_order_id="
                + java.net.URLEncoder.encode(clientOrderId, java.nio.charset.StandardCharsets.UTF_8);
            var order=objectMapper.readTree(sendRequest(url, "GET"));
            if(order==null || !order.isObject() || !clientOrderId.equals(order.path("client_order_id").asText(""))) {
                throw new IllegalStateException("Broker client order identity mismatch");
            }
            return order;
        } catch (Exception e) {
            // 404 and network failures are both UNKNOWN here. Never silently
            // release a durable order intent merely because the lookup failed.
            throw new IllegalStateException("Cannot reconcile order " + clientOrderId, e);
        }
    }

    /**
     * Place a bracket order with automatic take-profit and stop-loss.
     *
     * IMPORTANT: For fractional quantities, Alpaca does NOT support bracket orders.
     * This method will fall back to a simple DAY order and return a result indicating
     * that the position needs client-side SL/TP monitoring.
     *
     * @return BracketOrderResult indicating whether server-side protection was applied
     */
    public BracketOrderResult placeBracketOrder(String symbol, double qty, String side,
                                   double takeProfitPrice, double stopLossPrice,
                                   Double stopLossLimitPrice, Double limitPrice) {
        try {
            // Create main order object
            var order = objectMapper.createObjectNode()
                .put("symbol", symbol)
                .put("qty", String.format("%.9f", qty))
                .put("side", side)
                .put("type", limitPrice != null ? "limit" : "market");

            // Check if fractional - use small epsilon for floating point comparison
            boolean isFractional = Math.abs(qty - Math.floor(qty)) > 0.0001;

            if (isFractional) {
                logger.warn("⚠️ FRACTIONAL ORDER: {} {} shares of {} - NO bracket protection available!",
                    String.format("%.4f", qty), side, symbol);
                logger.warn("   → Position will require client-side SL/TP monitoring (10-second check cycle)");

                // Remove bracket params and force DAY
                order.put("time_in_force", "day");
                // We cannot send take_profit or stop_loss for simple orders

                if (limitPrice != null) {
                    order.put("limit_price", String.format("%.2f", limitPrice));
                }

                var body = objectMapper.writeValueAsString(order);
                logger.info("Placing SIMPLE order (fractional fallback): {}", body);
                sendRequest(config.baseUrl() + "/v2/orders", "POST", body);

                // Return result indicating NO bracket protection
                return BracketOrderResult.withoutBracket(symbol, qty);

            } else {
                // Whole shares: Use Bracket + GTC
                order.put("time_in_force", "gtc");
                order.put("order_class", "bracket");

                // Add Take Profit
                var takeProfit = objectMapper.createObjectNode()
                    .put("limit_price", String.format("%.2f", takeProfitPrice));
                order.set("take_profit", takeProfit);

                // Add Stop Loss
                var stopLoss = objectMapper.createObjectNode()
                    .put("stop_price", String.format("%.2f", stopLossPrice));
                if (stopLossLimitPrice != null) {
                    stopLoss.put("limit_price", String.format("%.2f", stopLossLimitPrice));
                }
                order.set("stop_loss", stopLoss);

                if (limitPrice != null) {
                    order.put("limit_price", String.format("%.2f", limitPrice));
                    // NOTE: Bracket orders do NOT support extended hours on Alpaca.
                }

                var body = objectMapper.writeValueAsString(order);
                logger.info("Placing BRACKET order with SL/TP protection: {}", body);
                sendRequest(config.baseUrl() + "/v2/orders", "POST", body);

                // Return result indicating full bracket protection
                return BracketOrderResult.withBracket(symbol, qty);
            }
        } catch (Exception e) {
            logger.error("Failed to place bracket order for {}", symbol, e);
            return BracketOrderResult.failed(symbol, qty, e.getMessage());
        }
    }

    /**
     * Place a bracket order with automatic take-profit and stop-loss.
     * This is the RECOMMENDED way to place orders for live trading as it provides
     * automatic position protection even if the bot crashes or loses connection.
     * 
     * @param symbol Stock symbol (e.g., "SPY")
     * @param qty Quantity of shares
     * @param side "buy" or "sell"
     * @param takeProfitPrice Limit price for take-profit order
     * @param stopLossPrice Stop price for stop-loss order
     * @param stopLossLimitPrice Optional limit price for stop-loss (null for stop-market)
     * @return Order response JSON
     */
    public String placeBracketOrder(String symbol, double qty, String side, 
                                   double takeProfitPrice, double stopLossPrice, 
                                   Double stopLossLimitPrice) throws Exception {
        logger.info("Placing BRACKET {} order: {} {} shares (TP=${}, SL=${})", 
                   side.toUpperCase(), symbol, qty, 
                   String.format("%.2f", takeProfitPrice),
                   String.format("%.2f", stopLossPrice));
        
        // Build stop_loss object
        String stopLossJson;
        if (stopLossLimitPrice != null) {
            stopLossJson = String.format("""
                "stop_loss": {
                    "stop_price": "%.2f",
                    "limit_price": "%.2f"
                }
                """, stopLossPrice, stopLossLimitPrice);
        } else {
            stopLossJson = String.format("""
                "stop_loss": {
                    "stop_price": "%.2f"
                }
                """, stopLossPrice);
        }
        
        var orderJson = String.format("""
            {
                "symbol": "%s",
                "qty": %.9f,
                "side": "%s",
                "type": "market",
                "time_in_force": "gtc",
                "order_class": "bracket",
                "take_profit": {
                    "limit_price": "%.2f"
                },
                %s
            }
            """, symbol, qty, side, takeProfitPrice, stopLossJson);
        
        return sendRequest(config.baseUrl() + "/v2/orders", "POST", orderJson);
    }
    
    /**
     * Get intraday bars for a symbol
     * @param symbol Stock symbol
     * @param timeframe Timeframe (1Min, 5Min, 15Min, 1Hour, 1Day)
     * @param limit Number of bars to retrieve
     * @return List of bars
     */
    public List<Bar> getBars(String symbol, String timeframe, int limit) throws Exception {
        logger.debug("Fetching {} {} bars for {}", limit, timeframe, symbol);
        
        // Calculate start time based on timeframe.
        // Calendar days needed = (limit * bar_minutes / 390 trading_min_per_day) * 2 safety buffer + 3 for weekends.
        // This ensures we always get enough bars even after a weekend or holiday.
        var now = java.time.ZonedDateTime.now(java.time.ZoneId.of("America/New_York"));
        var start = switch (timeframe) {
            case "1Min"  -> now.minusDays((long)(limit /  390.0 * 2) + 3);
            case "5Min"  -> now.minusDays((long)(limit /   78.0 * 2) + 3);
            case "15Min" -> now.minusDays((long)(limit /   26.0 * 2) + 3);
            case "1Hour" -> now.minusDays((long)(limit /    6.5 * 2) + 3);
            case "1Day"  -> now.minusDays(limit * 2L);
            default      -> now.minusDays(limit / 6L + 3);
        };
        
        var startStr = start.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        // sort=desc returns the most recent `limit` bars (newest first), so today's data is
        // always included regardless of how wide the start window is. The IEX feed with
        // sort=asc + a wide start window would exhaust limit on old bars, leaving recent bars
        // unfetched (confirmed for intraday: IEX returned bars only up to Aug 10 on Aug 14).
        // CRITICAL FIX (2026-09-19): this was previously intraday-only — "1Day" kept sort=asc
        // on the theory that the "strip today's forming bar" logic below needed stable
        // ordering, but that logic works identically after the reverse-to-oldest-first step
        // applied below, regardless of which sort fetched the data. Confirmed live: with the
        // old sort=asc, getBars(symbol, "1Day", limit) silently returned only the OLDEST
        // `limit` bars whenever the true trading-day count in [start, now) exceeded `limit`
        // (e.g. PositionSizer's ATR calc, getMarketHistory's identical bug fixed the same way).
        // PAGINATION (2026-10-29): a single request is capped at 10,000 bars by Alpaca itself,
        // regardless of plan tier -- that cap, not the feed, was the real reason backtests
        // couldn't see more than ~25 days of 1-min history (10,000 / 390 bars-per-day). Alpaca's
        // own `next_page_token` lets one logical request span many HTTP calls; this follows it
        // until either `limit` bars are collected or the feed runs out of history, capped at
        // MAX_PAGES as a sane ceiling against a runaway loop (50,000 bars is already far more
        // than any strategy here uses in one evaluation).
        final int MAX_PAGES = 5;
        var bars = new ArrayList<Bar>();
        String pageToken = null;
        for (int page = 0; page < MAX_PAGES && bars.size() < limit; page++) {
            int pageLimit = Math.min(10_000, limit - bars.size());
            var urlBuilder = new StringBuilder(String.format(
                "https://data.alpaca.markets/v2/stocks/%s/bars?timeframe=%s&feed=iex&limit=%d&start=%s&sort=desc",
                symbol, timeframe, pageLimit,
                java.net.URLEncoder.encode(startStr, java.nio.charset.StandardCharsets.UTF_8)));
            if (pageToken != null) {
                urlBuilder.append("&page_token=").append(java.net.URLEncoder.encode(pageToken, java.nio.charset.StandardCharsets.UTF_8));
            }
            var response = sendRequest(urlBuilder.toString(), "GET");
            var root = objectMapper.readTree(response);

            var barsArray = root.get("bars");
            int countThisPage = 0;
            if (barsArray != null && barsArray.isArray()) {
                for (var barNode : barsArray) {
                    bars.add(objectMapper.treeToValue(barNode, Bar.class));
                    countThisPage++;
                }
            }
            var tokenNode = root.get("next_page_token");
            pageToken = (tokenNode != null && !tokenNode.isNull()) ? tokenNode.asText() : null;
            if (pageToken == null || countThisPage == 0) break; // no more history available
        }

        // Bars were fetched newest-first; reverse to oldest-first for indicator calculations.
        java.util.Collections.reverse(bars);

        // Strip today's forming daily bar so indicators never see an incomplete close.
        if ("1Day".equals(timeframe)) {
            java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York"));
            bars.removeIf(b -> b.timestamp()
                .atZone(java.time.ZoneId.of("America/New_York"))
                .toLocalDate()
                .isEqual(today));
        }
        logger.debug("Retrieved {} {} bars for {}", bars.size(), timeframe, symbol);
        return bars;
    }

    public List<Bar> getMarketHistory(String symbol, int limit) throws Exception {
        logger.debug("Fetching {} bars for {}", limit, symbol);

        // Request more days back to ensure we get enough trading days (skipping weekends/holidays)
        var start = java.time.ZonedDateTime.now(java.time.ZoneId.of("America/New_York"))
                .minusDays(limit * 2L)
                .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        // CRITICAL FIX (2026-09-19): Alpaca's bars endpoint defaults to sort=asc. With `start`
        // deliberately set far in the past (to guarantee enough trading days exist) and no `end`,
        // an ascending sort + limit returns the OLDEST `limit` bars in that window, not the most
        // recent — confirmed live: getMarketHistory("SPY", 100) was returning Mar 4 - Jul 27 2026
        // on Sep 20 2026, missing the most recent ~2 months entirely, whenever the true trading-day
        // count between `start` and now exceeded `limit`. This is the exact same failure mode
        // getBars() already fixed for intraday timeframes via sort=desc (see its comment: "IEX feed
        // with sort=asc + a wide start window would exhaust limit on old bars, leaving today's bars
        // unfetched") — that fix was never applied here. Every MACD/Momentum daily signal live has
        // been computed on stale history for as long as this bug existed.
        var url = String.format("https://data.alpaca.markets/v2/stocks/%s/bars?timeframe=1Day&feed=iex&limit=%d&start=%s&sort=desc",
                symbol, limit, java.net.URLEncoder.encode(start, java.nio.charset.StandardCharsets.UTF_8));
        var response = sendRequest(url, "GET");
        var root = objectMapper.readTree(response);

        var bars = new ArrayList<Bar>();
        var barsArray = root.get("bars");

        if (barsArray != null && barsArray.isArray()) {
            for (var barNode : barsArray) {
                bars.add(objectMapper.treeToValue(barNode, Bar.class));
            }
        }
        // sort=desc returns newest-first; reverse to oldest-first for indicator calculations
        // (EMA/SMA/RSI all assume chronological order), matching getBars()'s intraday handling.
        java.util.Collections.reverse(bars);

        // Strip today's forming daily bar — it's incomplete until 4PM ET close.
        // Indicators (MACD, RSI, MA) computed on a live bar compare a settled
        // daily close to an intraday snapshot, producing misleading signals.
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York"));
        bars.removeIf(b -> b.timestamp()
            .atZone(java.time.ZoneId.of("America/New_York"))
            .toLocalDate()
            .isEqual(today));
        logger.debug("Retrieved {} bars for {} (today's forming bar stripped)", bars.size(), symbol);
        return bars;
    }

    java.util.Map<String,List<Bar>> scanBars(java.util.Collection<String> symbols, String frame,
            java.time.Instant start, java.time.Instant through) throws Exception {
        return AlpacaBarBatch.fetch(symbols,frame,start,through,objectMapper,url -> sendRequest(url,"GET"));
    }

    private String sendRequest(String url, String method) throws Exception {
        return sendRequest(url, method, null);
    }

    private String sendRequest(String url, String method, String body) throws Exception {
        return sendRequest(url, method, body, null, java.time.Clock.systemUTC());
    }

    /** Only created by the concrete transport before HttpClient.send is entered. */
    static final class TransportDeadlineElapsed extends IllegalStateException {
        private TransportDeadlineElapsed() { super("Deadline elapsed before HTTP dispatch"); }
    }

    private String sendRequest(String url, String method, String body,
            java.time.Instant deadline, java.time.Clock clock) throws Exception {
        // Apply rate limiting before making request
        rateLimiter.waitIfNeeded();
        
        var builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("APCA-API-KEY-ID", config.apiKey())
                .header("APCA-API-SECRET-KEY", config.apiSecret())
                .header("Content-Type", "application/json")
                .timeout(REQUEST_TIMEOUT);

        var request = switch (method.toUpperCase()) {
            case "GET" -> builder.GET().build();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body != null ? body : "{}")).build();
            case "DELETE" -> builder.DELETE().build();
            case "PATCH" -> builder.method("PATCH", HttpRequest.BodyPublishers.ofString(body != null ? body : "{}")).build();
            default -> throw new IllegalArgumentException(String.format("Unsupported HTTP method: %s", method));
        };

        // GET stays available during a future freeze. Mutable requests must
        // recheck cutoff after the transport's mutation permit is acquired.
        final HttpResponse<String> response;
        if ("GET".equals(request.method())) {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } else {
            try (var permit = MUTATIONS.enterMutation()) {
                if (deadline != null && !clock.instant().isBefore(deadline)) {
                    throw new TransportDeadlineElapsed();
                }
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            }
        }

        if (response.statusCode() >= 200 && response.statusCode() < 300) {
            // Success - record for adaptive rate limiting
            rateLimiter.recordSuccess();
            return response.body();
        } else if (response.statusCode() == 429) {
            // Rate limit hit - record and back off
            rateLimiter.recordRateLimit();
            var errorMsg = String.format("API Rate Limit (429) - backing off. Current delay: %dms", 
                rateLimiter.getCurrentDelay());
            logger.warn(errorMsg);
            throw new RuntimeException(errorMsg);
        } else {
            var errorMsg = String.format("API Request failed: %d - %s", response.statusCode(), response.body());
            if (response.statusCode() == 404) {
                logger.debug(errorMsg);
            } else if (response.statusCode() == 403 && response.body() != null
                       && response.body().contains("pattern day trading")) {
                logger.warn("PDT REJECTED: {}", errorMsg);
                throw new PDTRejectedException(errorMsg);
            } else {
                logger.error(errorMsg);
            }
            throw new RuntimeException(errorMsg);
        }
    }
}
