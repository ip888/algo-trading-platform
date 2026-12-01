package com.trading.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProfileAccountFailureTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void brokerExceptionRunsFallbackOnceAndPreventsContinuingIntoEntries() {
        var calls = new AtomicInteger();
        var timeout = new IllegalStateException("simulated timeout");
        var thrown = assertThrows(IllegalStateException.class, () ->
            ProfileManager.readCycleFunds(() -> { throw timeout; }, calls::incrementAndGet));
        assertSame(timeout, thrown);
        assertEquals(1, calls.get());
    }

    @Test void invalidPayloadsAlsoRunExitFallbackBeforeAborting() throws Exception {
        for (String payload : new String[]{"null", "{}", "{\"equity\":100}",
                "{\"equity\":true,\"buying_power\":1}", "{\"equity\":0,\"buying_power\":0}",
                "{\"equity\":\"NaN\",\"buying_power\":0}", "{\"equity\":100,\"buying_power\":\"oops\"}",
                "{\"equity\":100,\"buying_power\":\"Infinity\"}"}) {
            var account = JSON.readTree(payload);
            var calls = new AtomicInteger();
            assertThrows(IllegalStateException.class, () ->
                ProfileManager.readCycleFunds(() -> account, calls::incrementAndGet), payload);
            assertEquals(1, calls.get(), payload);
        }
    }

    @Test void validFundsRetainBrokerMetadataAndUseNormalExitPath() throws Exception {
        var account = JSON.readTree("{\"equity\":\"100.50\",\"buying_power\":0,\"daytrade_count\":2}");
        var result = ProfileManager.readCycleFunds(() -> account, () -> fail("unexpected exit fallback"));
        assertSame(account, result.account());
        assertEquals(100.5, result.equity());
        assertEquals(0.0, result.buyingPower());
    }
}
