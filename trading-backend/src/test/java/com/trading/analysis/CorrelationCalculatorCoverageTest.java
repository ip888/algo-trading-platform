package com.trading.analysis;

import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CorrelationCalculatorCoverageTest {
    private final BrokerClient client = mock(BrokerClient.class,
        withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final CorrelationCalculator calculator = new CorrelationCalculator(client);

    private double[] returns() {
        double[] values = new double[20];
        for (int i = 0; i < values.length; i++) values[i] = (i % 5 - 2) * 0.003 + (i % 3) * 0.001;
        return values;
    }

    private List<Bar> bars(LocalDate start, double[] changes) {
        List<Bar> result = new ArrayList<>();
        LocalDate day = start;
        double price = 100;
        for (int i = 0; i <= changes.length; i++) {
            if (i > 0) price *= 1 + changes[i - 1];
            result.add(new Bar(day.atTime(18, 0).toInstant(ZoneOffset.UTC), price, price, price, price, 1000));
            do { day = day.plusDays(1); } while (day.getDayOfWeek().getValue() >= 6);
        }
        return result;
    }

    private List<Bar> standardBars() { return bars(LocalDate.of(2026, 9, 1), returns()); }

    private void history(String symbol, List<Bar> bars) throws Exception {
        when(client.getMarketHistory(symbol, 21)).thenReturn(bars);
    }

    @Test void alignedReturnsRetainTheirCorrelationAndSymmetricMatrix() throws Exception {
        history("SPY", standardBars());
        history("QQQ", standardBars());
        var result = calculator.analyzePortfolio(List.of("SPY", "QQQ"));
        assertEquals(1, result.correlationMatrix().get("SPY").get("QQQ"), 1e-12);
        assertEquals(result.correlationMatrix().get("SPY").get("QQQ"), result.correlationMatrix().get("QQQ").get("SPY"));
        assertEquals(1, result.highCorrelations().size());
    }

    @Test void inverseReturnsRemainNegativeAndCountAsConcentrated() throws Exception {
        var inverse = returns();
        for (int i = 0; i < inverse.length; i++) inverse[i] = -inverse[i];
        history("SPY", standardBars());
        history("SH", bars(LocalDate.of(2026, 9, 1), inverse));
        var result = calculator.analyzePortfolio(List.of("SPY", "SH"));
        assertEquals(-1, result.correlationMatrix().get("SPY").get("SH"), 1e-12);
        assertEquals(1, result.highCorrelations().size());
    }

    @Test void samePatternOnDifferentDatesDoesNotFabricateCorrelation() throws Exception {
        history("SPY", standardBars());
        history("QQQ", bars(LocalDate.of(2026, 11, 1), returns()));
        assertThrows(IllegalStateException.class, () -> calculator.analyzePortfolio(List.of("SPY", "QQQ")));
    }

    @Test void missingSessionDoesNotPairItsMultidayReturnWithASingleDay() throws Exception {
        var incomplete = standardBars();
        incomplete.remove(10);
        history("SPY", standardBars());
        history("QQQ", incomplete);
        var result = calculator.analyzePortfolio(List.of("SPY", "QQQ"));
        assertEquals(1, result.correlationMatrix().get("SPY").get("QQQ"), 1e-12);
    }

    @Test void insufficientOverlapIsUnknownEvenWhenBothSeriesHaveEnoughBars() throws Exception {
        history("SPY", standardBars());
        history("QQQ", new ArrayList<>(standardBars().subList(7, 21)));
        assertThrows(IllegalStateException.class, () -> calculator.analyzePortfolio(List.of("SPY", "QQQ")));
    }

    @Test void zeroVarianceIsUnknownRatherThanUncorrelated() throws Exception {
        history("SPY", standardBars());
        history("QQQ", bars(LocalDate.of(2026, 9, 1), new double[20]));
        assertThrows(IllegalStateException.class, () -> calculator.analyzePortfolio(List.of("SPY", "QQQ")));
        assertThrows(IllegalStateException.class, () -> calculator.areHighlyCorrelated("SPY", "QQQ"));
    }

    @Test void failedSymbolCannotDisappearFromAPartialMatrix() throws Exception {
        history("SPY", standardBars());
        when(client.getMarketHistory("QQQ", 21)).thenThrow(new IllegalStateException("offline"));
        assertThrows(IllegalStateException.class, () -> calculator.analyzePortfolio(List.of("SPY", "QQQ")));
    }

    @Test void invalidDuplicateAndMissingBarsAreUnknown() throws Exception {
        List<List<Bar>> cases = new ArrayList<>();
        var duplicate = standardBars(); duplicate.add(duplicate.getFirst()); cases.add(duplicate);
        var nan = standardBars(); nan.set(3, new Bar(nan.get(3).timestamp(), 1, 1, 1, Double.NaN, 1)); cases.add(nan);
        var infinite = standardBars(); infinite.set(3, new Bar(infinite.get(3).timestamp(), 1, 1, 1, Double.POSITIVE_INFINITY, 1)); cases.add(infinite);
        var missingTime = standardBars(); missingTime.set(3, new Bar(null, 1, 1, 1, 1, 1)); cases.add(missingTime);
        cases.add(List.of());
        for (var invalid : cases) {
            history("SPY", standardBars()); history("QQQ", invalid);
            assertThrows(IllegalStateException.class, () -> calculator.analyzePortfolio(List.of("SPY", "QQQ")));
        }
    }

    @Test void normalizationAndChronologicalOrderingDoNotChangeValidExposure() throws Exception {
        var reversed = standardBars(); Collections.reverse(reversed);
        history("SPY", reversed); history("QQQ", standardBars());
        var result = calculator.analyzePortfolio(List.of("spy", "SPY", "qqq"));
        assertEquals(2, result.correlationMatrix().size());
        assertEquals(1, result.correlationMatrix().get("SPY").get("QQQ"), 1e-12);
        verify(client).getMarketHistory("SPY", 21);
    }

    @Test void anEmptyPortfolioNeedsNoHistoricalPairData() {
        assertTrue(calculator.analyzePortfolio(List.of()).correlationMatrix().isEmpty());
        verifyNoInteractions(client);
    }
}
