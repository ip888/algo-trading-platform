package com.trading.autonomous;

import com.trading.config.Config;
import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class AdaptiveSizingBoundariesTest {
    private Config config(boolean enabled, double maximum) {
        Config config = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(config.isPositionSizingAutoTuningEnabled()).thenReturn(enabled);
        when(config.getPositionSizingKellyFraction()).thenReturn(maximum);
        when(config.getPositionSizingMaxPercent()).thenReturn(maximum);
        return config;
    }

    @Test
    void highWinRateCannotRaiseConfiguredCeilings() {
        TradeDatabase db = mock(TradeDatabase.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(db.getTradeStatistics()).thenReturn(new TradeDatabase.TradeStatistics(40, .70, 1.0));
        AdaptiveParameterManager manager = new AdaptiveParameterManager(config(true, .07), db);
        manager.forceEvaluation();
        assertEquals(.07, manager.getAdaptiveKellyFraction(), 0);
        assertEquals(.07, manager.getAdaptiveMaxPositionPercent(), 0);
    }

    @Test
    void minimumTuningFloorCannotIncreaseSmallConfiguredCeilingsOnPoorPerformance() {
        TradeDatabase db = mock(TradeDatabase.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(db.getTradeStatistics()).thenReturn(new TradeDatabase.TradeStatistics(40, .30, -1.0));
        AdaptiveParameterManager manager = new AdaptiveParameterManager(config(true, .04), db);
        manager.forceEvaluation();
        assertEquals(.04, manager.getAdaptiveKellyFraction(), 0);
        assertEquals(.04, manager.getAdaptiveMaxPositionPercent(), 0);
    }

    @Test
    void explicitOptOutKeepsConfiguredSizeEvenWithPoorPerformance() {
        TradeDatabase db = mock(TradeDatabase.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(db.getTradeStatistics()).thenReturn(new TradeDatabase.TradeStatistics(40, .30, -1.0));
        AdaptiveParameterManager manager = new AdaptiveParameterManager(config(false, .25), db);
        manager.forceEvaluation();
        assertEquals(.25, manager.getAdaptiveKellyFraction(), 0);
        assertEquals(.25, manager.getAdaptiveMaxPositionPercent(), 0);
    }
}
