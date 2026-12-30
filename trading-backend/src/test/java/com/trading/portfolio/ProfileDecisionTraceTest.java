package com.trading.portfolio;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import com.trading.strategy.StrategyManager;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProfileDecisionTraceTest extends ProfileManagerTestBase {
    @Test
    void missingBarDoesNotStopEvaluationOfTheNextSymbol() throws Exception {
        setUpCommon();
        when(mockConfig.getSymbolBlacklist()).thenReturn(Set.of());
        var barTime = Instant.now();
        when(mockClient.getLatestBar("QQQ"))
            .thenReturn(Optional.of(new Bar(barTime, 100, 100, 100, 100, 1)));
        var marketData = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(marketData.getMarketHistory("QQQ", 100)).thenReturn(List.of());
        setField("strategyManager", new StrategyManager(marketData));

        var logger = (Logger) LoggerFactory.getLogger(ProfileManager.class);
        var events = new ListAppender<ILoggingEvent>() {
            @Override protected void append(ILoggingEvent event) {
                event.prepareForDeferredProcessing();
                super.append(event);
            }
        };
        events.start();
        logger.addAppender(events);
        try {
            var method = ProfileManager.class.getDeclaredMethod("tradeSymbol", String.class, List.class,
                double.class, double.class, MarketRegime.class, double.class, String.class);
            method.setAccessible(true);
            for (String symbol : List.of("SPY", "QQQ")) {
                method.invoke(profileManager, symbol, List.of("SPY", "QQQ"), 1000, 500,
                    MarketRegime.WEAK_BULL, 15, "[MAIN]");
                assertNull(MDC.get("decision"));
            }
            var missing = events.list.stream().filter(e -> e.getFormattedMessage().contains("missing latest bar"))
                .findFirst().orElseThrow();
            var hold = events.list.stream().filter(e -> e.getFormattedMessage().contains("strategy_decision=HOLD"))
                .findFirst().orElseThrow();
            String decisionId = hold.getMDCPropertyMap().get("decision");
            assertNotNull(decisionId);
            assertNotNull(missing.getMDCPropertyMap().get("decision"));
            assertNotEquals(decisionId, missing.getMDCPropertyMap().get("decision"));
            assertTrue(hold.getFormattedMessage().contains(barTime.toString()));
            assertEquals(1, getField("evaluatedSymbols"));
            assertEquals(1, getField("missingBars"));
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test void dashboardUsesOneAnalysisForBothWidgets() throws Exception {
        setUpCommon();
        var analyzer = mock(com.trading.analysis.MarketAnalyzer.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        setField("marketAnalyzer", analyzer);
        when(analyzer.analyze(anyList())).thenReturn(new com.trading.analysis.MarketAnalyzer.MarketAnalysis(
            com.trading.analysis.MarketTrend.NEUTRAL, 20, 50, java.util.Map.of(), "neutral"));
        profileManager.broadcastDashboard(true, 20);
        verify(analyzer, times(1)).analyze(anyList());
    }
}
