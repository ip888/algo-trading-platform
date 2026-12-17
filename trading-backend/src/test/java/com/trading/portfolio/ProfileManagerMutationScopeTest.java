package com.trading.portfolio;

import com.trading.api.ResilientBrokerClient;
import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProfileManagerMutationScopeTest extends ProfileManagerTestBase {

    private void initializeObservedCycle(AtomicBoolean admitted, boolean successful) throws Exception {
        setUpCommon();
        setField("reasons", new ArrayList<String>());
        when(mockClient.beginMutationScope()).thenAnswer(ignored -> {
            assertTrue(admitted.compareAndSet(false, true), "profile scope already admitted");
            return (ResilientBrokerClient.MutationScope) () -> {
                assertTrue(admitted.compareAndSet(true, false), "profile scope released twice");
            };
        });
        doAnswer(ignored -> {
            assertTrue(admitted.get(), "cycle telemetry escaped the profile scope");
            return null;
        }).when(mockDatabase).recordEvaluationCycle(eq("alpaca"), eq("MAIN"), any(),
                eq(successful), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), any(TradeDatabase.ScanDetail.class));
    }

    @Test void profileScopeCoversLocalCycleWritesAndFinalTelemetry() throws Exception {
        var admitted = new AtomicBoolean(false);
        initializeObservedCycle(admitted, true);
        profileManager.runObservedCycleWithMutationScope(() ->
                assertTrue(admitted.get(), "cycle must be admitted before local/broker work"));
        assertFalse(admitted.get());
        verify(mockDatabase).recordEvaluationCycle(eq("alpaca"), eq("MAIN"), any(),
                eq(true), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), any(TradeDatabase.ScanDetail.class));
        verify(mockClient).beginMutationScope();
    }

    @Test void failedCycleTelemetryStaysScopedAndPermitIsReleased() throws Exception {
        var admitted = new AtomicBoolean(false);
        initializeObservedCycle(admitted, false);
        var failure = new IllegalStateException("synthetic failure");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> profileManager.runObservedCycleWithMutationScope(() -> {
                    assertTrue(admitted.get());
                    throw failure;
                })));
        assertFalse(admitted.get());
        verify(mockDatabase).recordEvaluationCycle(eq("alpaca"), eq("MAIN"), any(),
                eq(false), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), any(TradeDatabase.ScanDetail.class));
    }

    @Test void rejectedAdmissionRunsNeitherCycleNorTelemetry() throws Exception {
        setUpCommon();
        when(mockClient.beginMutationScope()).thenThrow(new IllegalStateException("admission closed"));
        assertThrows(IllegalStateException.class,
                () -> profileManager.runObservedCycleWithMutationScope(() -> fail("cycle admitted while frozen")));
        verify(mockDatabase, never()).recordEvaluationCycle(anyString(), anyString(), any(),
                anyBoolean(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), any(TradeDatabase.ScanDetail.class));
    }
}

