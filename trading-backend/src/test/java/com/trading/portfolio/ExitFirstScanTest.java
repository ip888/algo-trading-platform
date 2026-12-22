package com.trading.portfolio;

import com.trading.risk.TradePosition;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExitFirstScanTest extends ProfileManagerTestBase {
    private final ProfileManager.CycleFunds initial = new ProfileManager.CycleFunds(null,1000,10);

    @BeforeEach void init() throws Exception {
        setUpCommon();
        setField("reconciledInventory", List.of(brokerPos("SPY",2,100,102)));
        setField("sessionRiskAccountId","account1");
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockDatabase.unresolvedUrgentExits("alpaca")).thenReturn(List.of());
        when(mockClient.getOpenOrders(null)).thenReturn(MAPPER.createArrayNode());
        when(mockClient.getConfirmedSellFillPrice("SPY")).thenReturn(102.0);
        when(mockClient.getAccount()).thenReturn(MAPPER.readTree("""
                {"id":"account1","status":"ACTIVE","trading_blocked":false,"account_blocked":false,
                 "buying_power":"200","cash":"180","non_marginable_buying_power":"180","equity":"1050"}
                """));
    }

    @Test void processHeldAndOffTargetBeforeNewCandidatesOnce() {
        var result=ProfileManager.exitFirstOrder(List.of("AAA","BBB","CCC","AAA"),List.of("CCC","DDD"));
        assertEquals(List.of("CCC","DDD","AAA","BBB"),List.copyOf(result));
    }

    @Test void unchangedExposureNeverCreatesBuyingPower() {
        portfolio.setPosition("SPY",Optional.of(new TradePosition("SPY",100,2,99,110,Instant.now())));
        assertSame(initial,profileManager.afterExitFunds(initial,"[MAIN]"));
        verify(mockClient,never()).getAccount();
    }

    @Test void confirmedExitCanUseActualFundsWithoutIncreasingEquityBudget() {
        var funds=profileManager.afterExitFunds(initial,"[MAIN]");
        assertEquals(200,funds.buyingPower());
        assertEquals(1000,funds.equity());
    }

    @Test void missingFillResidualOrderMissingJournalOrWrongAccountNeverReleaseFunds() throws Exception {
        when(mockClient.getConfirmedSellFillPrice("SPY")).thenReturn(Double.NaN,102d);
        assertNull(profileManager.afterExitFunds(initial,"[MAIN]"));
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",1,100,102)));
        assertNull(profileManager.afterExitFunds(initial,"[MAIN]"));
        when(mockClient.getPositions()).thenReturn(List.of());
        when(mockClient.getOpenOrders(null)).thenReturn(MAPPER.readTree("[{\"symbol\":\"SPY\"}]"),MAPPER.createArrayNode());
        assertNull(profileManager.afterExitFunds(initial,"[MAIN]"));
        when(mockDatabase.hasOpenTrade("SPY","alpaca")).thenReturn(true,false);
        assertNull(profileManager.afterExitFunds(initial,"[MAIN]"));
        setField("sessionRiskAccountId","other");
        assertNull(profileManager.afterExitFunds(initial,"[MAIN]"));
    }
}
