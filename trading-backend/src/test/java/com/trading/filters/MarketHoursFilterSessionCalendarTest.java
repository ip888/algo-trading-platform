package com.trading.filters;

import com.trading.config.Config;
import java.time.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketHoursFilterSessionCalendarTest {
    private static final ZoneId NY = ZoneId.of("America/New_York");

    private MarketHoursFilter at(String local, boolean extended) {
        Config config = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(config.isExtendedHoursEnabled()).thenReturn(extended);
        Clock clock = Clock.fixed(LocalDateTime.parse(local).atZone(NY).toInstant(), ZoneOffset.UTC);
        return new MarketHoursFilter(config, clock);
    }

    @Test void publishedEarlyClosesHaveExclusiveOnePmBoundary() {
        for (String date : new String[]{"2025-07-03","2025-11-28","2025-12-24",
                "2026-11-27","2026-12-24","2027-11-26","2028-07-03","2028-11-24"}) {
            assertEquals(LocalTime.of(13,0), MarketHoursFilter.regularSessionClose(LocalDate.parse(date)), date);
            assertTrue(at(date+"T12:59:59", false).isMarketOpen(), date);
            assertFalse(at(date+"T13:00:00", false).isMarketOpen(), date);
        }
    }

    @Test void lateSessionClosesAtFiveOnEarlyCloseDays() {
        assertEquals("POST_MARKET", at("2026-12-24T13:00:00", true).getCurrentSession());
        assertTrue(at("2026-12-24T16:59:59", true).isMarketOpen());
        assertFalse(at("2026-12-24T17:00:00", true).isMarketOpen());
    }

    @Test void normalSessionAndDstUseNewYorkTime() {
        assertEquals(LocalTime.of(16,0), MarketHoursFilter.regularSessionClose(LocalDate.of(2026,12,1)));
        assertTrue(at("2026-07-06T09:30:00", false).isMarketOpen());
        assertTrue(at("2026-12-01T09:30:00", false).isMarketOpen());
        assertFalse(at("2026-12-01T16:00:00", false).isMarketOpen());
        assertTrue(at("2027-12-31T10:00:00", false).isMarketOpen());
    }

    @Test void holidaysWeekendsAndUnsupportedYearsNeverGuessAnOpenSession() {
        for (String date : new String[]{"2026-07-03","2026-11-26","2026-12-05","2028-12-25","2029-01-02"}) {
            assertNull(MarketHoursFilter.regularSessionClose(LocalDate.parse(date)),date);
            assertFalse(at(date+"T10:00:00", false).isMarketOpen(),date);
        }
        assertFalse(MarketHoursFilter.isSupportedCalendarDate(LocalDate.of(2029,1,2)));
        assertTrue(at("2029-01-02T10:00:00",false).getClosedReason().contains("coverage unavailable"));
    }

    @Test void openingWindowNeverWrapsOrExtendsBeyondActualClose() {
        assertTrue(MarketHoursFilter.isInOpeningWindow(LocalDateTime.parse("2026-12-24T12:00:00").atZone(NY), Integer.MAX_VALUE));
        assertFalse(MarketHoursFilter.isInOpeningWindow(LocalDateTime.parse("2026-12-24T13:00:00").atZone(NY), Integer.MAX_VALUE));
        assertFalse(at("2026-12-01T10:15:00",false).isInOpeningWindow(45));
        assertTrue(at("2026-12-01T10:14:59",false).isInOpeningWindow(45));
        assertFalse(at("2026-12-01T09:29:59",false).isInOpeningWindow(45));
    }
}
