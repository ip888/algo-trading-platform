package com.trading.websocket;

import io.javalin.Javalin;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class TradingStreamTest {
    @Test void clientReceivesPongOverTradingRoute() throws Exception {
        var server = Javalin.create().ws("/trading", ws -> {
            ws.onConnect(TradingWebSocketHandler::onConnect);
            ws.onMessage(TradingWebSocketHandler::onMessage);
            ws.onClose(TradingWebSocketHandler::onClose);
            ws.onError(TradingWebSocketHandler::onError);
        }).start("127.0.0.1", 0);
        try (var client = HttpClient.newHttpClient()) {
            var pong = new CompletableFuture<Boolean>();
            var socket = client.newWebSocketBuilder().buildAsync(
                URI.create("ws://127.0.0.1:" + server.port() + "/trading"), new WebSocket.Listener() {
                    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                        if (data.toString().contains("\"pong\"")) pong.complete(true);
                        ws.request(1);
                        return null;
                    }
                }).get(5, TimeUnit.SECONDS);
            try {
                socket.sendText("{\"type\":\"ping\"}", true).get(5, TimeUnit.SECONDS);
                assertTrue(pong.get(5, TimeUnit.SECONDS));
            } finally {
                socket.abort();
            }
        } finally {
            server.stop();
        }
    }
}
