package com.trading.portfolio;

import com.trading.persistence.TradeDatabase;
import com.trading.risk.TradePosition;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProfileRotationTest extends ProfileManagerTestBase {
    @Test void requiresLiveMatchedProtectionAndExactLot() throws Exception {
        setUpCommon();
        var entered=Instant.now().minusSeconds(7200);
        portfolio.setPosition("OLD",Optional.of(new TradePosition("OLD",100,10,98,105,entered)));
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("OLD",10,100,100)));
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(
                new TradeDatabase.ReconciliationLot(17,"OLD",entered,100,10,0,"entry",null)));
        var orders=MAPPER.createArrayNode();
        var stop=orders.addObject().put("id","stop").put("symbol","OLD").put("side","sell")
            .put("qty","10").put("filled_qty","0").put("status","new").put("type","stop").put("stop_price","98");
        var target=orders.addObject().put("id","limit").put("symbol","OLD").put("side","sell")
            .put("qty","10").put("filled_qty","0").put("status","new").put("type","limit");
        when(mockClient.getOpenOrders(null)).thenReturn(orders);
        when(mockClient.latestExitQuote("OLD")).thenAnswer(i->{
            var q=MAPPER.createObjectNode().put("symbol","OLD");
            q.putObject("quote").put("t",Instant.now().toString()).put("bp",100).put("ap",100.01).put("bs",1).put("as",1);
            return q;
        });
        var book=RotationLiveTest.book(0);
        var holdings=profileManager.rotationHoldings(book,2000);
        assertEquals(1,holdings.size());
        assertEquals("17",holdings.getFirst().lot());
        assertTrue(holdings.getFirst().discretionaryExitPermitted());
        stop.put("status","held");
        assertThrows(IllegalStateException.class,()->profileManager.rotationHoldings(book,2000));
        stop.put("status","new");
        target.put("filled_qty","1");
        assertThrows(IllegalStateException.class,()->profileManager.rotationHoldings(book,2000));
        target.put("filled_qty","0");
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("OLD",9,100,100)));
        assertThrows(IllegalStateException.class,()->profileManager.rotationHoldings(book,2000));
        verify(mockClient,times(1)).latestExitQuote("OLD");
    }
}
