package com.trading.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.trading.api.model.Bar;
import com.trading.api.model.BracketOrderResult;
import com.trading.api.model.Position;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Interface for market data and order execution. Implemented by AlpacaClient — the only
 * broker this bot trades through. Kept as an interface (rather than using AlpacaClient
 * directly) so ResilientBrokerClient, StrategyManager, and the analysis/backtest classes
 * can be tested against a fake/replay implementation without a real Alpaca connection.
 */
public interface BrokerClient {

    JsonNode getAccount() throws Exception;

    boolean validateAccountForTrading();

    default JsonNode getMarketCalendar(LocalDate date) throws Exception {
        throw new UnsupportedOperationException("Market calendar unavailable");
    }

    JsonNode getClock() throws Exception;

    Optional<Position> getPosition(String symbol);

    List<Position> getPositions() throws Exception;

    Optional<Bar> getLatestBar(String symbol);

    JsonNode getOpenOrders(String symbol);

    JsonNode getNews(String symbol, int limit);

    JsonNode getRecentOrders(String symbol);

    JsonNode getOrderHistory(String symbol, int limit);

    JsonNode getAccountActivities(String activityType, int limit);

    void cancelOrder(String orderId);

    void cancelAllOrders();

    void placeOrder(String symbol, double qty, String side, String type,
                    String timeInForce, Double limitPrice);

    default JsonNode latestExitQuote(String symbol) {
        throw new UnsupportedOperationException("Exit quote unavailable");
    }

    default JsonNode amendExitLimit(String orderId, String clientId, java.math.BigDecimal price, java.time.Instant quoteDeadline) {
        throw new UnsupportedOperationException("Tracked exit amendment unavailable");
    }

    void replaceOrder(String orderId, Double qty, Double limitPrice, Double stopPrice);

    void placeNativeStopOrder(String symbol, double qty, double stopPrice) throws Exception;

    void placeTrailingStopOrder(String symbol, double qty, String side, double trailPercent);

    BracketOrderResult placeBracketOrder(String symbol, double qty, String side,
                                         double takeProfitPrice, double stopLossPrice,
                                         Double stopLossLimitPrice, Double limitPrice);

    /**
     * Submission with caller-persisted idempotency identifier.
     * Implementations that cannot honor client_order_id must reject, not silently
     * downgrade to the unsafe legacy order method.
     */
    default BracketOrderResult placeBracketOrderTracked(String symbol, double qty, String side,
            double takeProfitPrice, double stopLossPrice, Double stopLossLimitPrice,
            Double limitPrice, String clientOrderId) {
        throw new UnsupportedOperationException("Tracked broker orders are not supported");
    }

    /** Tracked single-leg market/limit order. Must honor the provided client_order_id. */
    default void placeOrderTracked(String symbol, double qty, String side, String type,
                                   String timeInForce, Double limitPrice, String clientOrderId) {
        throw new UnsupportedOperationException("Tracked single-leg orders are not supported");
    }

    /** Exact broker status of a known order ID, used to confirm cancellation. */
    default JsonNode getOrderById(String orderId) {
        throw new UnsupportedOperationException("Broker order-id lookup is not supported");
    }

    /** Exact lookup for crash recovery. Fail on unknown API state; 404 is not proof of rejection. */
    default JsonNode getOrderByClientOrderId(String clientOrderId) {
        throw new UnsupportedOperationException("Broker order-id reconciliation is not supported");
    }

    String placeBracketOrder(String symbol, double qty, String side,
                             double takeProfitPrice, double stopLossPrice,
                             Double stopLossLimitPrice) throws Exception;

    List<Bar> getBars(String symbol, String timeframe, int limit) throws Exception;

    List<Bar> getMarketHistory(String symbol, int limit) throws Exception;
}
