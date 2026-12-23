package com.trading.filters;

import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static com.trading.analysis.MarketRegimeDetector.VolatilitySource.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VolatilityFilterTest {
    private final Instant now = Instant.parse("2022-02-02T15:45:00Z");
    private final BrokerClient client = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final VolatilityFilter filter = new VolatilityFilter(client, Clock.fixed(now, ZoneOffset.UTC));

    private Optional<Bar> bar(double price, long age) {
        return Optional.of(new Bar(now.minusSeconds(age), price, price, price, price, 100));
    }

    @Test
    void genuineIndexPreservesSpikeAndDoesNotReadEtf() {
        when(client.getLatestBar("VIX")).thenReturn(bar(26, 300));
        assertEquals(VIX, filter.currentObservation().source());
        assertEquals(26.0, filter.getCurrentVIX());
        assertFalse(filter.isVolatilityAcceptable());
        verify(client, never()).getLatestBar("VIXY");
    }

    @Test
    void staleIndexAndFreshProxyNeverProduceIndexPoints() {
        when(client.getLatestBar("VIX")).thenReturn(bar(40, 301));
        when(client.getLatestBar("VIXY")).thenReturn(bar(250, 0));
        assertEquals(VIXY_PROXY, filter.currentObservation().source());
        assertTrue(Double.isNaN(filter.getCurrentVIX()));
        assertEquals(VolatilityFilter.VolatilityState.UNKNOWN, filter.getVolatilityState());
    }

    @Test
    void errorAndFutureProxyFailClosedWithoutFabricatingCalm() throws Exception {
        when(client.getLatestBar("VIX")).thenThrow(new IllegalStateException());
        when(client.getLatestBar("VIXY")).thenReturn(bar(10, -1));
        assertEquals(UNAVAILABLE, filter.currentObservation().source());
        assertTrue(Double.isNaN(filter.getCurrentVIX()));
        assertFalse(filter.isVolatilityAcceptable());
        verify(client, never()).getMarketHistory(anyString(), anyInt());
    }
}
