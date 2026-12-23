package com.trading.portfolio;

import com.trading.persistence.TradeDatabase;
import com.trading.risk.TradePosition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LossGuardRegressionTest extends ProfileManagerTestBase {
    private ExitEvaluator exits;
    private final Instant close = Instant.now().plusSeconds(600);
    private static final String STOP = """
        [{"id":"s1","symbol":"SPY","side":"sell","qty":"2","type":"stop","status":"new","stop_price":"99.00"}]
        """;

    @BeforeEach void setupRisk() throws Exception {
        setUpCommon();
        exits = (ExitEvaluator) getField("exitEvaluator");
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
    }

    private TradePosition track(String symbol,double stop) {
        var p = new TradePosition(symbol,100,2,stop,110,Instant.now());
        portfolio.setPosition(symbol, Optional.of(p));
        return p;
    }

    @Test void earlyPassLeavesOtherPositionsForNormalAnalysisAndNeverSubmitsTwice() {
        track("SPY",99);
        track("QQQ",99);
        when(mockClient.getPositions()).thenReturn(List.of(
                brokerPos("SPY",2,100,98),brokerPos("QQQ",2,100,101)));
        when(mockClient.getConfirmedSellFillPrice("SPY")).thenReturn(98.0);
        var handled = new java.util.HashSet<String>();
        assertTrue(exits.checkAllPositionsForRiskExits("[MAIN]",close,handled,true));
        assertEquals(java.util.Set.of("SPY"),handled);
        when(mockClient.getPositions()).thenReturn(List.of(
                brokerPos("SPY",2,100,98),brokerPos("QQQ",2,100,98)));
        when(mockClient.getConfirmedSellFillPrice("QQQ")).thenReturn(98.0);
        exits.checkAllPositionsForRiskExits("[MAIN]",close,handled,false);
        verify(mockClient).placeUrgentSellBefore("SPY",2,close);
        verify(mockClient).placeUrgentSellBefore("QQQ",2,close);
    }

    @Test void ordinaryTargetCannotBecomeAnUrgentMarketOrder() {
        track("SPY",99);
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,111)));
        assertTrue(exits.checkAllPositionsForRiskExits("[MAIN]",close));
        verify(mockClient,never()).placeUrgentSellBefore(anyString(),anyDouble(),any());
        verify(mockClient,never()).placeOrderDirect(anyString(),anyDouble(),anyString(),anyString(),anyString(),any());
        verify(mockDatabase,never()).rememberUrgentExit(anyString(),anyString(),anyLong(),anyString());
    }

    @Test void discretionarySellsKeepNormalCircuitBreakerAndDeadline() {
        assertThrows(IllegalStateException.class,()->exits.submitDiscretionaryExit("SPY",2,null));
        assertThrows(IllegalStateException.class,()->exits.submitDiscretionaryExit("SPY",2,Instant.EPOCH));
        exits.submitDiscretionaryExit("SPY",2,close);
        verify(mockClient).placeEodSellBefore("SPY",2,close);
        verify(mockClient,never()).placeUrgentSellBefore(anyString(),anyDouble(),any());
    }

    @Test void unknownFillDoesNotClearTrackingOrBookProfitAtTheQuote() {
        var local=track("SPY",99);
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,98)));
        when(mockClient.getConfirmedSellFillPrice("SPY")).thenThrow(new IllegalStateException());
        assertThrows(IllegalStateException.class,()->exits.handleSell("SPY",98,local,"[MAIN]",close));
        verify(mockClient).placeEodSellBefore("SPY",2,close);
        assertTrue(portfolio.getPosition("SPY").isPresent());
        verify(mockDatabase,never()).closeTrade(anyString(),any(),anyDouble(),anyDouble(),anyString(),anyString());
    }

    @Test void raisedFloorIsBoundToOneLot(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        Instant time = Instant.now();
        try (var db = new TradeDatabase(dir.resolve("stop.db").toString())) {
            db.recordTrade("SPY","test","MAIN","alpaca",time,100,2,99,110);
            assertFalse(db.raiseOpenLotStop("SPY","alpaca",time.plusSeconds(1),2,99,101));
            assertFalse(db.raiseOpenLotStop("SPY","alpaca",time,1,99,101));
            assertFalse(db.raiseOpenLotStop("SPY","alpaca",time,2,99,98));
            assertTrue(db.raiseOpenLotStop("SPY","alpaca",time,2,99,101));
            assertFalse(db.raiseOpenLotStop("SPY","alpaca",time,2,99,102));
            assertEquals(101,db.getOpenTradeRecords("alpaca").getFirst().stopLoss());
            db.recordTrade("SPY","test","MAIN","alpaca",time.plusSeconds(1),100,2,99,110);
            assertFalse(db.raiseOpenLotStop("SPY","alpaca",time,2,101,102));
        }
    }

    @Test void failedWriteKeepsLocalFloorButCannotAuthorizePatchUntilSameLotIsVerified() throws Exception {
        var local = track("SPY",99);
        when(mockConfig.isBreakevenStopEnabled()).thenReturn(true);
        when(mockConfig.getBreakevenTriggerPercent()).thenReturn(0.5);
        when(mockDatabase.raiseOpenLotStop("SPY","alpaca",local.entryTime(),2,99,100))
                .thenReturn(false,false,true);
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,101)));
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.readTree(STOP),
                MAPPER.readTree(STOP.replace("99.00","100.00")));
        exits.checkBreakevenStop("[MAIN]","SPY",100,1,2);
        assertEquals(100,portfolio.getPosition("SPY").orElseThrow().stopLoss());
        exits.checkBreakevenStop("[MAIN]","SPY",100,1,2);
        verify(mockClient,never()).replaceOrder(anyString(),any(),any(),any());
        exits.checkBreakevenStop("[MAIN]","SPY",100,1,2);
        verify(mockClient).replaceOrder("s1",null,null,100d);
        verify(mockClient,never()).cancelOrder(anyString());
    }

    @Test void noSaleAtZeroInvalidOrNegativePrice() {
        var local=track("SPY",99);
        for (double price : new double[]{0,-1,Double.NaN,Double.POSITIVE_INFINITY}) {
            var pos=brokerPos("SPY",2,100,price);
            assertTrue(Double.isNaN(ExitEvaluator.verifiedMark(pos)));
            assertFalse(ExitEvaluator.breached(local,price,2.5));
            when(mockClient.getPositions()).thenReturn(List.of(pos));
            assertFalse(exits.checkAllPositionsForRiskExits("[MAIN]",close));
        }
        verify(mockClient,never()).placeUrgentSellBefore(anyString(),anyDouble(),any());
    }

    @Test void equalThresholdAndIndependentMaxLossApplyWithoutEntryScan() {
        assertTrue(ExitEvaluator.breached(track("SPY",99),99,2.5));
        assertFalse(ExitEvaluator.breached(track("SPY",99),99.01,2.5));
        var local=track("SPY",90);
        assertTrue(ExitEvaluator.breached(local,97.50,2.5));
        assertFalse(ExitEvaluator.breached(local,97.51,2.5));
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,97.5)));
        when(mockClient.getConfirmedSellFillPrice("SPY")).thenReturn(97.4);
        exits.checkAllPositionsForRiskExits("[MAIN]",close);
        verify(mockClient).placeUrgentSellBefore("SPY",2,close);
        verify(mockClient,times(1)).getConfirmedSellFillPrice("SPY");
        verify(mockDatabase).closeTrade(eq("SPY"),any(),eq(97.4),anyDouble(),eq("alpaca"),eq("strategy_exit"));
    }

    @Test void lossPathCannotSubmitAfterCloseOrWithMissingDeadline() {
        assertThrows(IllegalStateException.class,()->exits.submitRiskExit("SPY",2,null));
        assertThrows(IllegalStateException.class,()->exits.submitRiskExit("SPY",2,Instant.EPOCH));
        verify(mockClient,never()).placeUrgentSellBefore(anyString(),anyDouble(),any());
        verify(mockClient,never()).placeOrderDirect(anyString(),anyDouble(),anyString(),anyString(),anyString(),any());
    }

    @Test void noBlindSecondSaleWhenStopWorkingOrReadUnavailable() throws Exception {
        track("SPY",99);
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,98)));
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.readTree(STOP)).thenThrow(new IllegalStateException());
        exits.checkAllPositionsForRiskExits("[MAIN]",close);
        exits.checkAllPositionsForRiskExits("[MAIN]",close);
        verify(mockClient,never()).placeUrgentSellBefore(anyString(),anyDouble(),any());
        verify(mockClient,never()).cancelOrder(anyString());
        verify(mockDatabase,never()).closeTrade(anyString(),any(),anyDouble(),anyDouble(),anyString(),anyString());
        assertTrue(portfolio.getPosition("SPY").isPresent());
    }

    @Test void oneBadLotDoesNotSuppressTheNextStop() {
        track("SPY",99);
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("QQQ",2,100,102),brokerPos("SPY",2,100,98)));
        when(mockDatabase.wasRecentlyClosed(eq("QQQ"),anyString(),anyLong())).thenThrow(new IllegalStateException());
        when(mockClient.getConfirmedSellFillPrice("SPY")).thenReturn(98.0);
        assertFalse(exits.checkAllPositionsForRiskExits("[MAIN]",close));
        verify(mockClient).placeUrgentSellBefore("SPY",2,close);
    }

    @Test void validPersistedRaisedStopSurvivesOrphanRecovery() {
        when(mockDatabase.getOpenTradeRecords("alpaca")).thenReturn(List.of(
                new TradeDatabase.OpenTradeRecord("SPY",100,2,101,110,Instant.now(),0)));
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,103)));
        exits.checkAllPositionsForRiskExits("[MAIN]",close);
        assertEquals(101,portfolio.getPosition("SPY").orElseThrow().stopLoss());
    }

    @Test void orphanAtRaisedFloorRetainsWorkingStopWithoutSecondSale() throws Exception {
        when(mockDatabase.getOpenTradeRecords("alpaca")).thenReturn(List.of(
                new TradeDatabase.OpenTradeRecord("SPY",100,2,101,110,Instant.now(),0)));
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,101)));
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.readTree(STOP.replace("99.00","101.00")));
        var handled = new java.util.HashSet<String>();
        exits.checkAllPositionsForRiskExits("[MAIN]",close,handled,false);
        assertEquals(101,portfolio.getPosition("SPY").orElseThrow().stopLoss());
        assertTrue(handled.contains("SPY"));
        verify(mockClient,never()).placeUrgentSellBefore(anyString(),anyDouble(),any());
        verify(mockClient,never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
    }

    @Test void orphanBelowRaisedFloorUsesVerifiedExitInSamePass() throws Exception {
        when(mockDatabase.getOpenTradeRecords("alpaca")).thenReturn(List.of(
                new TradeDatabase.OpenTradeRecord("SPY",100,2,102,110,Instant.now(),0)));
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,101)));
        when(mockClient.getConfirmedSellFillPrice("SPY")).thenReturn(100.75);
        exits.checkAllPositionsForRiskExits("[MAIN]",close);
        verify(mockClient).placeUrgentSellBefore("SPY",2,close);
        verify(mockClient,never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
        verify(mockDatabase).closeTrade(eq("SPY"),any(),eq(100.75),anyDouble(),eq("alpaca"),eq("strategy_exit"));
        assertTrue(portfolio.getPosition("SPY").isEmpty());
    }

    @Test void ambiguousCrossedFloorCannotAuthorizeAnOrder() throws Exception {
        var row = new TradeDatabase.OpenTradeRecord("SPY",100,2,102,110,Instant.now(),0);
        when(mockDatabase.getOpenTradeRecords("alpaca")).thenReturn(List.of(row,row));
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,101)));
        assertFalse(exits.checkAllPositionsForRiskExits("[MAIN]",close));
        verify(mockClient,never()).placeUrgentSellBefore(anyString(),anyDouble(),any());
        verify(mockClient,never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
        assertTrue(portfolio.getPosition("SPY").isEmpty());
    }

    @Test void weakProtectionIsNotEnoughAndPriceUsesTheWirePrecision() throws Exception {
        var positions=List.of(brokerPos("SPY",2,100,102));
        track("SPY",99.004);
        when(mockClient.getOpenOrders(null)).thenReturn(MAPPER.readTree(STOP));
        assertEquals(ProfileManager.StopCheck.OBSERVED,profileManager.inspectLocalStops(positions));
        track("SPY",99.01);
        assertEquals(ProfileManager.StopCheck.UNVERIFIED,profileManager.inspectLocalStops(positions));
        when(mockClient.getPositions()).thenReturn(positions);
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.readTree(STOP),MAPPER.readTree(STOP.replace("99.00","99.02")));
        exits.raiseBrokerStop("SPY",99.011,2);
        verify(mockClient).replaceOrder("s1",null,null,99.02);
    }
}
