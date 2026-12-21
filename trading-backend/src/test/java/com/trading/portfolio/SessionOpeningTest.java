package com.trading.portfolio;

import com.trading.persistence.TradeDatabase;
import com.trading.risk.CircuitBreakerState;
import java.time.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SessionOpeningTest {
    @Test void sessionOpensWithARealCheckpointInWinterAndSummer() throws Exception {
        for (var date : new LocalDate[]{LocalDate.of(2026,12,21), LocalDate.of(2026,7,6)}) {
            var ny = ZoneId.of("America/New_York");
            var open = date.atTime(9,30).atZone(ny).toInstant();
            var times = new ProfileManager.EodSession(open, open.plusSeconds(23400), open.plusSeconds(22500));
            var current = new AtomicReference<>(open.minusSeconds(20));
            Clock clock = new Clock() {
                public ZoneId getZone() { return ny; }
                public Clock withZone(ZoneId zone) { assertEquals(ny, zone); return this; }
                public Instant instant() { return current.get(); }
            };
            var ctor = CircuitBreakerState.class.getDeclaredConstructor(int.class, double.class, Clock.class);
            ctor.setAccessible(true);
            var breaker = ctor.newInstance(3, 0.05, clock);
            try (var db = new TradeDatabase(":memory:")) {
                Runnable observe = () -> breaker.observeLiveSession(db, "acct", 1000, true);
                assertEquals(ProfileManager.EodPhase.BEFORE_OPEN,
                        ProfileManager.prepareSessionPhase(times, current.get(), false, observe));
                assertTrue(db.loadOwnedCheckpoint("alpaca","acct",date).isPresent());
                current.set(open.plusSeconds(21));
                assertEquals(ProfileManager.EodPhase.BEFORE_DEADLINE,
                        ProfileManager.prepareSessionPhase(times, current.get(), false, () -> fail("late bootstrap")));
                observe.run();
                assertFalse(breaker.shouldHaltEntries());
                assertFalse(breaker.needsIdleProof());
                breaker.observeLiveSession(db, "acct", 900, true);
                assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, breaker.tripReason());
            }
        }
    }
}
