package com.trading.portfolio;

import com.trading.persistence.TradeDatabase;
import com.trading.risk.CircuitBreakerState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

class FinalBuyAdmissionTest extends ProfileManagerTestBase {
    @Test void siblingTripCommittedDuringSizingBlocksNewIntent(@TempDir Path dir) throws Exception {
        setUpCommon();
        when(mockConfig.isCircuitBreakerEnabled()).thenReturn(true);
        var breaker = new CircuitBreakerState(1, 0.03);
        breaker.rolloverIfNewDay(1000);
        var gate = (RiskGate) getField("riskGate");
        gate.circuitBreakers().put("alpaca", breaker);
        var path = dir.resolve("shared.db").toString();
        try (var entryDb = new TradeDatabase(path); var siblingDb = new TradeDatabase(path)) {
            setField("database", entryDb);
            setField("sessionRiskAccountId", "same-account");
            breaker.syncSessionTrip(entryDb, "alpaca", "same-account");
            assertFalse(breaker.shouldHaltEntries());
            assertTrue(profileManager.claimFinalBuyIntent("QQQ", "admitted-before-trip", 1, 90, 110));

            var sibling = new CircuitBreakerState(1, 0.03);
            sibling.rolloverIfNewDay(1000);
            sibling.recordTrade(-10);
            sibling.syncSessionTrip(siblingDb, "alpaca", "same-account");
            // This profile is still working with its earlier, clear in-memory snapshot.
            assertFalse(breaker.shouldHaltEntries());
            assertFalse(profileManager.claimFinalBuyIntent("SPY", "refused-after-trip", 1, 90, 110));
            assertNull(entryDb.getBrokerEntryIntent("alpaca", "SPY"));
        }
    }

    @Test void urgentIncidentDuringSizingBlocksEntryRegardlessOfBreakerSetting(@TempDir Path dir) throws Exception {
        setUpCommon();
        var breaker = new CircuitBreakerState(1, 0.03);
        breaker.rolloverIfNewDay(1000);
        ((RiskGate) getField("riskGate")).circuitBreakers().put("alpaca", breaker);
        var path = dir.resolve("incident.db").toString();
        try (var entryDb = new TradeDatabase(path); var siblingDb = new TradeDatabase(path)) {
            setField("database", entryDb);
            setField("sessionRiskAccountId", "account-a");
            assertTrue(entryDb.unresolvedUrgentExits("alpaca").isEmpty());
            siblingDb.rememberUrgentExit("ALPACA", "QQQ", 123, "unknown exit state");
            for (boolean enabled : new boolean[]{true, false}) {
                when(mockConfig.isCircuitBreakerEnabled()).thenReturn(enabled);
                assertFalse(profileManager.claimFinalBuyIntent("SPY", "refused-buy", 1, 90, 110));
                assertNull(entryDb.getBrokerEntryIntent("alpaca", "SPY"));
            }
            assertTrue(entryDb.claimBrokerEntryIntent("other-broker", "SPY", "unaffected"));
        }
    }

    @Test void missingEnabledBreakerOrAccountCannotClaimIntent() throws Exception {
        setUpCommon();
        when(mockConfig.isCircuitBreakerEnabled()).thenReturn(true);
        var gate = (RiskGate) getField("riskGate");
        gate.circuitBreakers().remove("alpaca");
        assertFalse(profileManager.claimFinalBuyIntent("SPY", "absent-breaker", 1, 90, 110));
        var breaker = new CircuitBreakerState(1, 0.03);
        breaker.rolloverIfNewDay(1000);
        gate.circuitBreakers().put("alpaca", breaker);
        assertFalse(profileManager.claimFinalBuyIntent("SPY", "unknown-account", 1, 90, 110));
    }
}
