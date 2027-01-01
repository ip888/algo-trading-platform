package com.trading.strategy;

import com.trading.persistence.TradeDatabase;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.trading.strategy.EtfEconomics.*;
import static com.trading.analysis.MarketRegimeDetector.MarketRegime.*;
import static org.junit.jupiter.api.Assertions.*;

class LiveEtfPolicyTest {
    private final Instant at=Instant.parse("2026-12-10T15:30:00Z");
    private RankedUniverse.Pick pick(String market,double range,String... sources) {
        var proposals=Arrays.stream(sources).map(s->new IntradayEngine.Proposal(s,.8,true,"fixture")).toList();
        return new RankedUniverse.Pick("XLE",WEAK_BEAR,at,100,market,proposals,1e6,range);
    }
    @Test void supportedBuyNeedsNoExpectancyHistoryAndCannotBypassFreshness() {
        var valid=pick("UP",.002,"TREND","MOMENTUM");
        assertEquals("ETF24_NORMAL",admit(valid,"XLE",WEAK_BEAR,at).code());
        assertNull(admit(valid,"XLE",WEAK_BEAR,at.plusSeconds(120)).model());
        assertNull(admit(valid,"SPY",WEAK_BEAR,at).model());
        assertNull(admit(valid,"XLE",STRONG_BEAR,at).model());
        var recovery=pick("UP",.002,"MEAN_REVERSION");
        assertEquals("ETF24_BEAR_VETO",admit(recovery,"XLE",WEAK_BEAR,at).code());
        assertFalse(inUniverse("NVDA"));
        assertFalse(inUniverse("SQQQ"));
    }
    @Test void priceRoundingAndLimitMatterAtCostBoundary() {
        assertFalse(targetCoversCosts(100,null,100.104,10));
        assertTrue(targetCoversCosts(100,null,100.11,10));
        assertFalse(targetCoversCosts(100,100.05,100.11,10));
        var a=assess(pick("UP",.001,"TREND","MOMENTUM"));
        assertEquals(101,target(a,100,101.5));
        assertEquals(100.5,target(a,100,100.5));
    }
    @Test void fastProtectionDelayCannotTransferToAnotherLot() {
        try(var db=new TradeDatabase(":memory:")) {
            db.recordTradeWithContext("XLE","MACD","ALPACA","alpaca",at,100,3,99,101.5,"WEAK_BEAR",20,.3,"atp_test");
            assertFalse(db.fastEtfEntry("alpaca","XLE",at,100,3));
            db.setEntryReason("XLE","alpaca","MACD | TEST | etf24=FAST");
            assertTrue(db.fastEtfEntry("alpaca","XLE",at,100,3));
            assertFalse(db.fastEtfEntry("alpaca","XLE",at.plusSeconds(1),100,3));
            assertFalse(db.fastEtfEntry("alpaca","XLE",at,100,2));
            assertFalse(db.fastEtfEntry("alpaca","XLE",at,101,3));
        }
    }
}
