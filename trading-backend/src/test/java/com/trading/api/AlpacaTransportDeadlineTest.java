package com.trading.api;

import com.trading.config.Config;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class AlpacaTransportDeadlineTest {
    private final Instant deadline = Instant.parse("2026-12-17T21:00:00Z");
    private final HttpClient transport = mock(HttpClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));

    private AlpacaClient client() {
        Config config = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(config.baseUrl()).thenReturn("https://example.invalid");
        when(config.apiKey()).thenReturn("unit-test-key");
        when(config.apiSecret()).thenReturn("unit-test-secret");
        when(config.getApiRequestDelayMs()).thenReturn(0L);
        return new AlpacaClient(config, transport);
    }

    @Test void expiredSellDoesNotDispatch() {
        var alpaca = client();
        assertThrows(AlpacaClient.TransportDeadlineElapsed.class, () ->
                alpaca.placeOrderTrackedBefore("SPY", 1, "sell", "market", "day", null, "test-sell",
                        deadline, Clock.fixed(deadline, ZoneOffset.UTC)));
        verifyNoInteractions(transport);
    }

    @Test void expiredAmendmentDoesNotDispatch() {
        var alpaca = client();
        assertThrows(AlpacaClient.TransportDeadlineElapsed.class, () ->
                alpaca.amendExitLimitBefore("order", "test-amend", new BigDecimal("102"),
                        deadline, Clock.fixed(deadline.plusMillis(1), ZoneOffset.UTC)));
        verifyNoInteractions(transport);
    }

    @Test void IOExceptionAfterDispatchRemainsAmbiguous() throws Exception {
        var alpaca = client();
        when(transport.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenThrow(new IOException("simulated uncertain response"));
        var error = assertThrows(IllegalStateException.class, () ->
                alpaca.amendExitLimitBefore("order", "test-amend", new BigDecimal("102"),
                        deadline, Clock.fixed(deadline.minusMillis(1), ZoneOffset.UTC)));
        assertFalse(error instanceof AlpacaClient.TransportDeadlineElapsed);
        verify(transport).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test void frozenProcessRejectsAllTransportMutationsAcrossClientsButAllowsReadOnlyProbes() throws Exception {
        // Both clients use an injected mock transport; never contact Alpaca.
        var first = client();
        var second = client();
        try (var lease = AlpacaClient.MUTATIONS.tryFreeze(java.time.Duration.ZERO).orElseThrow()) {
            var sellError = assertThrows(IllegalStateException.class, () ->
                    first.placeOrderTracked("SPY", 1, "sell", "market", "day", null, "test-sell"));
            assertInstanceOf(BrokerMutationBarrier.MutationFrozen.class, sellError.getCause());
            var amendmentError = assertThrows(IllegalStateException.class, () ->
                    second.amendExitLimit("order", "test-amend", new BigDecimal("102")));
            assertInstanceOf(BrokerMutationBarrier.MutationFrozen.class, amendmentError.getCause());
            var cancelError = assertThrows(RuntimeException.class, () -> first.cancelOrder("order"));
            assertInstanceOf(BrokerMutationBarrier.MutationFrozen.class, cancelError.getCause());
            var cancelAllError = assertThrows(RuntimeException.class, second::cancelAllOrders);
            assertInstanceOf(BrokerMutationBarrier.MutationFrozen.class, cancelAllError.getCause());
            verifyNoInteractions(transport);

            // Avoid inline-mocking the JDK HttpResponse interface on Java 25.
            // The injected transport returns an entirely local response.
            when(transport.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(call -> new HttpResponse<String>() {
                        private final HttpRequest request = call.getArgument(0);
                        public int statusCode() { return 200; }
                        public HttpRequest request() { return request; }
                        public java.util.Optional<HttpResponse<String>> previousResponse() {
                            return java.util.Optional.empty();
                        }
                        public java.net.http.HttpHeaders headers() {
                            return java.net.http.HttpHeaders.of(java.util.Map.of(), (name, value) -> true);
                        }
                        public String body() { return "{\"status\":\"ACTIVE\"}"; }
                        public java.util.Optional<javax.net.ssl.SSLSession> sslSession() {
                            return java.util.Optional.empty();
                        }
                        public java.net.URI uri() { return request.uri(); }
                        public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
                    });
            assertEquals("ACTIVE", second.getAccount().path("status").asText());
            verify(transport).send(argThat(request -> "GET".equals(request.method())), any(HttpResponse.BodyHandler.class));
            verifyNoMoreInteractions(transport);
        }
        assertFalse(AlpacaClient.MUTATIONS.admissionClosed());
    }
}

