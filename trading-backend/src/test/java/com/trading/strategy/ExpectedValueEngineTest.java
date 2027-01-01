package com.trading.strategy;

import com.trading.persistence.TradeDatabase.TradeRow;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static com.trading.analysis.MarketRegimeDetector.MarketRegime.*;
import static org.junit.jupiter.api.Assertions.*;

class ExpectedValueEngineTest {
    static final Instant CUT = Instant.parse("2026-08-20T15:00:00Z");
    static final String TAG = "E2_TREND / MACD Trend (Range, Fallback)";
    static TradeRow row(int i, String source, String mode, double change) {
        Instant exit = CUT.minusSeconds(i*86400L);
        return new TradeRow(i,"A","MACD",exit.minusSeconds(300),exit,100,100+change,2,2*change,
                "stop","MACD | "+source+" | regime="+mode+" vix=14.0");
    }
    @Test void separatesEntryRegimeAndUnderlyingStrategyAndExcludesFutureFills() {
        var e = ExpectedValueEngine.before(List.of(row(1,TAG,"RANGE_BOUND",1),
                row(2,TAG,"RANGE_BOUND",-1),row(0,TAG,"RANGE_BOUND",20),
                row(-1,TAG,"RANGE_BOUND",20),row(3,TAG,"WEAK_BEAR",3),
                row(4,"E2_TREND / MTF Direct Buy","RANGE_BOUND",2)),CUT);
        var a = e.estimate(TAG,RANGE_BOUND,250,10).orElseThrow();
        assertEquals(2,a.trades());
        assertEquals(-10,a.netBps(),1e-8);
        assertEquals(-.25,a.dollars(),1e-8);
        assertFalse(a.supported());
        assertEquals(3,e.report().size());
        assertEquals(300,e.estimate(TAG,WEAK_BEAR,500,0).orElseThrow().netBps(),1e-8);
        assertTrue(e.estimate(TAG,WEAK_BULL,250,10).isEmpty());
        assertTrue(e.estimate(TAG,RANGE_BOUND,250,Double.NaN).isEmpty());
    }
    @Test void manyRowsFromOneDayAreSparseAndBadAttributionIsNeverAnEstimate() {
        var rows = new ArrayList<TradeRow>();
        for (int i=1;i<=20;i++) rows.add(row(i,TAG,"RANGE_BOUND",1));
        var a = ExpectedValueEngine.before(rows,CUT).estimate(TAG,RANGE_BOUND,100,10).orElseThrow();
        assertEquals(89.95,a.netBps(),1e-8);
        assertTrue(a.supported());
        assertFalse(ExpectedValueEngine.before(Collections.nCopies(25,rows.getFirst()),CUT)
                .estimate(TAG,RANGE_BOUND,100,10).orElseThrow().supported());
        var legacy = ExpectedValueEngine.before(List.of(row(1,"legacy","UNKNOWN",5),
                row(2,"MACD","RANGE_BOUND",Double.NaN)),CUT);
        assertTrue(legacy.estimate("legacy",null,100,0).isEmpty());
        assertTrue(legacy.estimate("MACD",RANGE_BOUND,100,10).isEmpty());
        assertEquals(1,legacy.report().get("MACD@RANGE_BOUND").get("excluded"));
    }

    @Test void matchesOnlyTheInitialBracketAndDoesNotBorrowResultsWhenMissing() {
        var history=new ArrayList<TradeRow>();
        int id=0;
        for (var details:List.of(" sl=99.00 tp=101.50"," sl=99,01 tp=101,49"," sl=99.00 tp=101.00",
                " sl=100.00 tp=101.50"," sl=bad tp=101.50","")) {
            history.add(new TradeRow(++id,"X","MACD",CUT.minusSeconds(600),CUT.minusSeconds(1),
                    100,101,1,1,"target","MACD | "+TAG+" | regime=RANGE_BOUND"+details));
        }
        var e=ExpectedValueEngine.before(history,CUT);
        var a=e.matched(TAG,RANGE_BOUND,50,49.50,50.75,2,10).orElseThrow();
        assertEquals(2,a.trades());
        assertEquals(.8995,a.dollars(),1e-8);
        assertFalse(a.supported());
        assertEquals(1,e.matched(TAG,RANGE_BOUND,100,99,101,1,10).orElseThrow().trades());
        assertEquals(6,e.estimate(TAG,RANGE_BOUND,100,10).orElseThrow().trades());
        assertTrue(e.matched(TAG,RANGE_BOUND,100,99,102,1,10).isEmpty());
        assertTrue(e.matched(TAG,WEAK_BEAR,100,99,101.5,1,10).isEmpty());
        assertTrue(e.report().get(a.group().split(" SL")[0]).containsKey("openingBracketBps"));
    }
}
