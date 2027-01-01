package com.trading.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionCalibrationTest {
    private final ObjectMapper json=new ObjectMapper();
    private final ArrayNode orders=json.createArrayNode(), fills=json.createArrayNode();
    private static final Instant NOW=Instant.parse("2027-01-01T22:00:00Z");
    private void add(String side,int i,double vwap) {
        var when=NOW.minus(Duration.ofDays(i+1));
        String id=side+i;
        orders.addObject().put("symbol","XLE").put("side",side).put("id",id).put("type","market")
                .put("submitted_at",when.toString()).put("filled_avg_price",vwap).put("filled_qty","3");
        for (int j=1;j<=2;j++)
            fills.addObject().put("order_id",id).put("id",id+"-"+j).put("activity_type","FILL")
                    .put("symbol","XLE").put("side",side).put("qty",j).put("price",vwap)
                    .put("transaction_time",when.plusMillis(5).toString());
    }
    private ObjectNode quote(String symbol,Instant when) {
        var root=json.createObjectNode();
        root.putObject("quotes").putArray(symbol).addObject().put("t",when.minusNanos(1).toString())
                .put("bp",99.99).put("ap",100.01);
        return root;
    }
    @Test void signedCostDoesNotDoubleCountOrRewardImprovement() throws Exception {
        for(int i=0;i<5;i++) { add("buy",i,100.08); add("sell",i,100.03); }
        var r=ExecutionCalibration.measure(orders,fills,this::quote,NOW);
        assertEquals("BOTH_SIDES",r.status());
        assertEquals(5,r.buys().matched());
        assertEquals(8,r.buys().weightedBps(),1e-8);
        assertEquals(-3,r.sells().weightedBps(),1e-8);
        assertEquals(16,r.friction(10),1e-8);
        assertEquals(20,r.friction(20));
        assertTrue(json.writeValueAsString(r.buys()).contains("weightedBps"));
    }
    @Test void restartAcceptsOnlyRecentConsistentIexData() throws Exception {
        var now=Instant.now();
        var side=new ExecutionCalibration.Side(8,5,3,9);
        var cache=json.createObjectNode().put("feed","iex");
        cache.set("buy",json.valueToTree(side));
        cache.set("sell",json.valueToTree(side));
        var calc=new ExecutionCalibration();
        for(long days:new long[]{6,-1}) {
            calc.restore(cache.put("asOf",now.minus(Duration.ofDays(days)).toString()).toString(),now);
            assertEquals(10,calc.friction(10));
        }
        cache.put("asOf",now.toString());
        calc.restore(cache.put("feed","sip").toString(),now);
        assertEquals(10,calc.friction(10));
        calc.restore(cache.put("feed","iex").toString(),now);
        assertEquals(18,calc.friction(10));
        assertEquals("BOTH_SIDES",calc.status());
    }
    @Test void duplicatesTruncationFutureAndStaleQuotes() throws Exception {
        add("buy",0,100);
        for (long delay:new long[]{0,-1,6}) {
            var result=ExecutionCalibration.measure(orders,fills,(s,t)->quote(s,t.minusSeconds(delay).plusNanos(1)),NOW);
            assertEquals("NO_REFERENCE",result.status());
            assertEquals(10,result.friction(10));
        }
        fills.remove(0);
        assertEquals(1,ExecutionCalibration.measure(orders,fills,this::quote,NOW).rejected());
        fills.add(fills.get(0));
        assertThrows(IllegalArgumentException.class,()->ExecutionCalibration.measure(orders,fills,this::quote,NOW));
    }
    @Test void insufficientHistoryAndMissingPricesKeepConfiguredBudget() throws Exception {
        add("sell",0,99.9);
        var result=ExecutionCalibration.measure(orders,fills,this::quote,NOW);
        assertEquals("INSUFFICIENT",result.status());
        assertEquals(10,result.friction(10));
        ((ObjectNode)orders.get(0)).put("type","stop");
        assertEquals(0,ExecutionCalibration.measure(orders,fills,this::quote,NOW).sells().candidates());
    }
}
