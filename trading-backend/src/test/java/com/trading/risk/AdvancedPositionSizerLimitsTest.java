package com.trading.risk;

import com.trading.autonomous.AdaptiveParameterManager;
import com.trading.config.Config;
import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class AdvancedPositionSizerLimitsTest {
    private Config config;
    private TradeDatabase database;
    private AdaptiveParameterManager adaptive;
    private AdvancedPositionSizer sizer;

    @BeforeEach
    void setUp() {
        config = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        database = mock(TradeDatabase.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        adaptive = mock(AdaptiveParameterManager.class,
            withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(config.getPositionSizingMethod()).thenReturn("FIXED");
        when(config.getSmartCapitalReservePercent()).thenReturn(.01);
        when(config.getPositionSizingFixedPercent()).thenReturn(.25);
        when(config.getPositionSizingMaxPercent()).thenReturn(.25);
        when(config.getPositionSizingMinPercent()).thenReturn(.02);
        when(config.isPositionSizingVolatilityAdjustEnabled()).thenReturn(false);
        when(config.getAtrSizingRiskPercent()).thenReturn(.01);
        sizer = new AdvancedPositionSizer(config, database);
        sizer.setAdaptiveManager(adaptive);
    }

    @Test
    void fixedWithoutAutoTuningUsesConfiguredSizeAndDoesNotQueryKellyHistory() {
        when(config.isPositionSizingAutoTuningEnabled()).thenReturn(false);
        assertEquals(2.475, sizer.calculatePositionSize("TEST", 1000, 100, .2, 1), 1e-12);
        verifyNoInteractions(database, adaptive);
    }

    @Test
    void enabledPerformanceTuningCannotExceedHardConfiguredCap() {
        when(config.isPositionSizingAutoTuningEnabled()).thenReturn(true);
        when(adaptive.getAdaptiveMaxPositionPercent()).thenReturn(.4);
        assertEquals(2.475, sizer.calculatePositionSize("TEST", 1000, 100, .2, 1), 1e-12);
        when(adaptive.getAdaptiveMaxPositionPercent()).thenReturn(.15);
        assertEquals(1.485, sizer.calculatePositionSize("TEST", 1000, 100, .2, 1), 1e-12);
    }

    @Test
    void atrRiskTargetBelowMinimumReturnsZeroRatherThanAnOversizedOrder() {
        when(config.getAtrSizingRiskPercent()).thenReturn(.001);
        // Risk budget = $0.99; stop distance = $10, minimum notional = $19.80.
        assertEquals(0, sizer.calculateAtrPositionSize("TEST", 1000, 100, 90), 0);
        when(config.getAtrSizingRiskPercent()).thenReturn(.01);
        assertEquals(.99, sizer.calculateAtrPositionSize("TEST", 1000, 100, 90), 1e-12);
    }

    @Test
    void inconsistentMinFractionAndNonPositiveKellyDoNotCreateOrders() {
        when(config.getPositionSizingMinPercent()).thenReturn(.3);
        assertEquals(0, sizer.calculatePositionSize("TEST", 1000, 100, .2, 1), 0);
        when(config.getPositionSizingMethod()).thenReturn("KELLY");
        when(config.getPositionSizingMinPercent()).thenReturn(.02);
        when(config.getPositionSizingDefaultWinRate()).thenReturn(.2);
        when(config.getPositionSizingKellyRiskReward()).thenReturn(2.0);
        when(config.getPositionSizingKellyFraction()).thenReturn(.25);
        assertEquals(0, sizer.calculatePositionSize("TEST", 1000, 100, .2, 1), 0);
    }
}
