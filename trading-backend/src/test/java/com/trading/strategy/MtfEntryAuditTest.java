package com.trading.strategy;

import com.trading.analysis.MultiTimeframeAnalyzer.*;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

import static com.trading.analysis.MultiTimeframeAnalyzer.SignalType.*;
import static com.trading.analysis.MultiTimeframeAnalyzer.Timeframe.*;
import static com.trading.analysis.MultiTimeframeAnalyzer.TrendDirection.*;
import static com.trading.strategy.MtfEntryAudit.*;
import static com.trading.strategy.MtfEntryAudit.Route.*;
import static org.junit.jupiter.api.Assertions.*;

class MtfEntryAuditTest {
    private static TimeframeSignal bar(Timeframe frame, TrendDirection trend, SignalType signal, double price) {
        return new TimeframeSignal(frame,trend,1,signal,100,99,price);
    }
    private static MultiTimeframeAnalysis sample(TimeframeSignal... signals) {
        return new MultiTimeframeAnalysis("ABC",List.of(signals),true,STRONG_UP,1,BUY,Instant.EPOCH);
    }
    private final TimeframeSignal day = bar(ONE_DAY,STRONG_UP,BUY,102);
    private final TimeframeSignal hour = bar(ONE_HOUR,WEAK_UP,BUY,101);
    private final TimeframeSignal entry = bar(FIFTEEN_MIN,WEAK_UP,BUY,101);
    private final TimeframeSignal flat = bar(FIFTEEN_MIN,NEUTRAL,HOLD,100);

    @Test void oneChartCannotConfirmItselfEvenAtMaximumLegacyConfidence() {
        assertEquals(RECOVERY,route(sample(flat,bar(ONE_HOUR,NEUTRAL,HOLD,100),day)));
        assertEquals(MIXED,route(sample(flat,bar(ONE_HOUR,NEUTRAL,HOLD,100),bar(ONE_DAY,NEUTRAL,HOLD,100))));
        assertEquals(MIXED,route(sample(entry,bar(ONE_HOUR,NEUTRAL,HOLD,100),bar(ONE_DAY,NEUTRAL,HOLD,100))));
        assertFalse(admits(MIXED));
        assertEquals(CONFIRMED,route(sample(day,hour,entry)));
        assertEquals(CONFIRMED,route(sample(entry,hour,bar(ONE_DAY,NEUTRAL,HOLD,100))));
    }

    @Test void majorityCannotEraseDownsideOrChaseExtension() {
        assertEquals(BEARISH,route(sample(bar(FIFTEEN_MIN,WEAK_DOWN,SELL,99.5),hour,day)));
        assertEquals(BEARISH,route(sample(bar(FIFTEEN_MIN,STRONG_DOWN,HOLD,96),hour,day)));
        assertEquals(BEARISH,route(sample(entry,hour,bar(ONE_DAY,STRONG_DOWN,HOLD,92))));
        assertEquals(EXTENDED,route(sample(bar(FIFTEEN_MIN,STRONG_UP,HOLD,106),hour,day)));
        assertFalse(admits(EXTENDED));
        assertFalse(admits(BEARISH));
    }

    @Test void neutralRequiresLongerSupportAndPriceRecovery() {
        assertEquals(RECOVERY,route(sample(flat,hour,day)));
        assertTrue(admits(RECOVERY));
        assertEquals(MIXED,route(sample(bar(FIFTEEN_MIN,NEUTRAL,HOLD,99.9),hour,day)));
        assertEquals(MIXED,route(sample(bar(FIFTEEN_MIN,NEUTRAL,HOLD,103),hour,day)));
        assertEquals(MIXED,route(sample(flat,hour,bar(ONE_DAY,STRONG_UP,HOLD,106))));
    }

    @Test void missingInvalidOrDuplicateCannotSupplyVotes() {
        assertEquals(UNAVAILABLE,route(sample(day,day,entry)));
        assertEquals(UNAVAILABLE,route(sample(day,entry)));
        assertEquals(UNAVAILABLE,route(sample(day,hour,bar(FIFTEEN_MIN,WEAK_UP,BUY,Double.NaN))));
        assertEquals(UNAVAILABLE,route(sample(day,hour,bar(FIVE_MIN,WEAK_UP,BUY,101))));
        assertFalse(admits(UNAVAILABLE));
    }

    @Test void replayRejectsBadBarsAndExcludesPartialSessions() {
        String csv = "header\n2026-07-07T13:30:00Z,5,6,4,5,1\n";
        assertTrue(MtfReplayTest.sessions(csv).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> MtfReplayTest.sessions(csv+csv.substring(7)));
        assertThrows(IllegalArgumentException.class, () -> MtfReplayTest.sessions(csv.replace(",5,6,",",7,6,")));
    }
}
