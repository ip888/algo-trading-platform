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
    private ObjectNode order(String id,String symbol,String side,String type,Instant when,String qty) {
        return orders.addObject().put("id",id).put("symbol",symbol).put("side",side).put("type",type)
                .put("submitted_at",when.toString()).put("filled_qty",qty).put("filled_avg_price","100.08");
    }
    private ObjectNode fill(String orderId,String id,String symbol,String side,Instant when) {
        return fills.addObject().put("order_id",orderId).put("id",id).put("activity_type","FILL")
                .put("symbol",symbol).put("side",side).put("qty","1").put("price","100.08")
                .put("transaction_time",when.toString());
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
        cache.put("asOf",now.toString());
        // A legacy cache can look usable despite its deficient denominator.
        calc.restore(cache.toString(),now);
        assertEquals(10,calc.friction(10));
        cache.put("coverageVersion",2).put("windowStartExclusive",now.minus(Duration.ofDays(20)).toString())
                .put("rejected",6);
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

    @Test void bothMissingDirectionsCountAgainstSideCoverage() throws Exception {
        for (int i=0;i<5;i++) {
            add("buy",i,100.08);
            add("sell",i,99.92);
        }
        // Six filled orders with no activity, including a partially filled order.
        // Six orphan sell groups, with two activity rows in each group.
        for (int i=0;i<6;i++) {
            var when=NOW.minus(Duration.ofDays(i+1));
            order("missing-buy"+i,"XLE","buy","market",when,"1")
                    .put("status","partially_filled");
            fill("missing-sell"+i,"orphan"+i+"-a","XLE","sell",when.plusMillis(5));
            fill("missing-sell"+i,"orphan"+i+"-b","XLE","sell",when.plusMillis(6));
        }
        var result=ExecutionCalibration.measure(orders,fills,this::quote,NOW);
        assertEquals(11,result.buys().candidates());
        assertEquals(11,result.sells().candidates());
        assertEquals(5,result.buys().matched());
        assertEquals(5,result.sells().matched());
        assertEquals(12,result.rejected());
        assertEquals("INSUFFICIENT",result.status());
        assertEquals(10,result.friction(10));
    }

    @Test void onlyPotentiallyEligibleEvidenceCountsAndOtherSideRemainsIndependent() throws Exception {
        for (int i=0;i<5;i++) add("buy",i,100.08);
        var when=NOW.minusSeconds(600);
        order("unfilled","XLE","buy","limit",when,"0");
        order("resting-exit","XLE","sell","stop",when,"3");
        fill("resting-exit","resting-fill","XLE","sell",when.plusSeconds(1));
        order("different-universe","AAPL","buy","market",when,"1");
        fill("different-universe","outside-fill","AAPL","buy",when.plusSeconds(1));
        fill("outside-orphan","outside-orphan-fill","AAPL","sell",when.plusSeconds(2));
        fill("unknown-etf-order","orphan-etf-fill","XLE","sell",when.plusSeconds(3));
        var result=ExecutionCalibration.measure(orders,fills,this::quote,NOW);
        assertEquals(5,result.buys().candidates());
        assertEquals(1,result.sells().candidates()); // unknown type is conservatively included
        assertEquals(1,result.rejected());
        assertEquals("BUY_ONLY",result.status());
        assertEquals(16,result.friction(10),1e-8);
    }

    @Test void saturatedPagesUseStrictCommonInteriorAndExcludeBoundaryTies() throws Exception {
        for (int i=0;i<5;i++) add("buy",i,100.08);
        var boundary=NOW.minus(Duration.ofDays(7));
        order("at-cutoff","XLE","buy","market",boundary,"1");
        // Filling the activity page at exactly the boundary could hide more ties.
        for (int i=fills.size();i<100;i++) fill("old-orphan"+i,"old-fill"+i,"XLE","buy",boundary);
        var oldestOrder=NOW.minus(Duration.ofDays(10));
        for (int i=orders.size();i<250;i++) order("old-order"+i,"XLE","buy","market",oldestOrder,"1");
        var result=ExecutionCalibration.measure(orders,fills,this::quote,NOW);
        assertEquals(boundary,result.windowStartExclusive());
        assertEquals(5,result.buys().candidates());
        assertEquals(5,result.buys().matched());
        assertEquals(0,result.rejected());
        assertEquals("BUY_ONLY",result.status());
    }

    @Test void fullOrderPageBoundsTheActivityWindowAndUnorderedPagesFailClosed() throws Exception {
        for (int i=0;i<5;i++) add("buy",i,100.08);
        var boundary=NOW.minus(Duration.ofDays(6));
        fill("old-orphan","old-orphan-fill","XLE","buy",boundary);
        for (int i=orders.size();i<250;i++) order("at-order-boundary"+i,"XLE","buy","market",boundary,"1");
        var result=ExecutionCalibration.measure(orders,fills,this::quote,NOW);
        assertEquals(boundary,result.windowStartExclusive());
        assertEquals(5,result.buys().candidates());
        assertEquals("BUY_ONLY",result.status());
        ((ObjectNode)orders.get(orders.size()-1)).put("submitted_at",NOW.minusSeconds(1).toString());
        assertThrows(IllegalArgumentException.class,()->ExecutionCalibration.measure(orders,fills,this::quote,NOW));
    }

    @Test void zeroAndAbsentOrderQuantityCannotHideContradictoryFillEvidence() throws Exception {
        for (int i=0;i<5;i++) add("buy",i,100.08);
        var when=NOW.minusSeconds(300);
        order("zero-but-filled","XLE","buy","market",when,"0");
        fill("zero-but-filled","zero-fill","XLE","buy",when.plusSeconds(1));
        order("missing-quantity","XLE","buy","limit",when,"0").remove("filled_qty");
        var result=ExecutionCalibration.measure(orders,fills,this::quote,NOW);
        assertEquals(7,result.buys().candidates());
        assertEquals(5,result.buys().matched());
        assertEquals(2,result.rejected());
    }

    @Test void unknownOrConflictingOrphanIdentityCannotMakeAUsableSample() throws Exception {
        for (int i=0;i<5;i++) add("buy",i,100.08);
        var when=NOW.minusSeconds(300);
        fill("orphan","orphan-first","XLE","buy",when);
        fill("orphan","orphan-second","XLE","sell",when.plusSeconds(1));
        assertThrows(IllegalArgumentException.class,()->ExecutionCalibration.measure(orders,fills,this::quote,NOW));
        fills.remove(fills.size()-1);
        ((ObjectNode)fills.get(fills.size()-1)).put("side","unknown");
        assertThrows(IllegalArgumentException.class,()->ExecutionCalibration.measure(orders,fills,this::quote,NOW));
    }

    @Test void sampleEndExcludesLaterOrdersAndRejectsLaterFillsOfEarlierOrders() throws Exception {
        for (int i=0;i<5;i++) add("buy",i,100.08);
        order("later","XLE","buy","market",NOW.plusSeconds(1),"1");
        fill("later","later-fill","XLE","buy",NOW.plusSeconds(2));
        order("cross-boundary","XLE","buy","market",NOW.minusSeconds(1),"1");
        fill("cross-boundary","cross-boundary-fill","XLE","buy",NOW.plusSeconds(1));
        var result=ExecutionCalibration.measure(orders,fills,this::quote,NOW);
        assertEquals(6,result.buys().candidates());
        assertEquals(5,result.buys().matched());
        assertEquals(1,result.rejected());
    }
}
