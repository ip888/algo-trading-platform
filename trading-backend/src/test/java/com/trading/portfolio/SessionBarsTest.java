package com.trading.portfolio;

import com.trading.api.model.Bar;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SessionBarsTest {
    static final Instant OPEN = Instant.parse("2026-06-01T13:30:00Z");
    static final Instant EDGE = OPEN.plusSeconds(600);
    static Bar bar(int i, double close) {
        return new Bar(OPEN.plusSeconds(i*60L),close-0.5,close+1,close-1,close,10);
    }
    static List<Bar> details() {
        return List.of(bar(5,10),bar(6,12),bar(7,9),bar(8,13),bar(9,11));
    }
    @Test void repairUsesExactlyFiveNativeMinutesAndLeavesOriginalBarsIntact() {
        var first = bar(0,8);
        var rows = SessionBars.repair(OPEN,EDGE,List.of(first),details());
        assertSame(first,rows.getFirst());
        assertEquals(new Bar(OPEN.plusSeconds(300),9.5,14,8,11,50),rows.getLast());
        var extra = new ArrayList<>(details());
        extra.add(bar(10,900));
        assertEquals(rows,SessionBars.repair(OPEN,EDGE,List.of(first),extra));
    }
    @Test void noInterpolationAcrossGapsOrConflicts() {
        var original = List.of(bar(0,8));
        for (int i=0;i<5;i++) {
            var minutes = new ArrayList<>(details());
            minutes.remove(i);
            assertTrue(SessionBars.repair(OPEN,EDGE,original,minutes).isEmpty());
        }
        var duplicate = new ArrayList<>(details());
        duplicate.add(bar(9,11));
        assertTrue(SessionBars.repair(OPEN,EDGE,original,duplicate).isEmpty());
        var overflow = new ArrayList<>(details());
        overflow.set(1,new Bar(OPEN.plusSeconds(360),10,11,9,10,Long.MAX_VALUE));
        assertTrue(SessionBars.repair(OPEN,EDGE,original,overflow).isEmpty());
    }
    @Test void currentPricesPreferAffordableWholeSharesAndKeepExitsFirst() {
        var calls = new ArrayList<String>();
        var bars = SessionBars.read(List.of("A","B","C","HELD"),Set.of("HELD"),EDGE,(symbols,frame,start,end) -> {
            assertFalse(symbols.contains("HELD"));
            calls.add(frame);
            if ("5Min".equals(frame)) {
                var ok=List.of(bar(0,10),bar(5,10));
                return Map.of("A",ok,"B",List.of(bar(0,9)),"C",ok,"SPY",ok);
            }
            if (symbols.contains("B")) {
                assertEquals(Set.of("B"),Set.copyOf(symbols));
                assertEquals(OPEN,start);
                return Map.of("B",details());
            }
            return Map.of("A",List.of(bar(9,300)),"C",List.of(bar(4,18)));
        });
        assertEquals(List.of("5Min","1Min","1Min"),calls);
        assertEquals(Set.of("B"),bars.repaired());
        var prices = bars.prices(EDGE,EDGE.plusSeconds(5));
        assertEquals(Set.of("A","B"),prices.keySet());
        var order = ProfileManager.wholeShareOrder(new LinkedHashSet<>(List.of("A","C","B","HELD")),
                Set.of("HELD"),prices,Map.of(),125,EDGE.plusSeconds(5));
        assertEquals(List.of("HELD","B","C","A"),List.copyOf(order));
    }
    @Test void failureDoesNotInventAQuote() {
        var unavailable = SessionBars.read(List.of("X"),Set.of(),EDGE,(s,f,a,b)->{throw new IllegalStateException();});
        assertEquals(2,unavailable.failedReads());
        assertTrue(unavailable.prices(EDGE,EDGE).isEmpty());
        assertTrue(unavailable.five().isEmpty());
        assertSame(SessionBars.EMPTY,SessionBars.read(List.of("X"),Set.of("X"),EDGE,
                (s,f,a,b)->fail("Read held symbol")));
    }
}
