package com.trading.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static com.trading.portfolio.ProfileManager.EodPhase.*;
import static org.junit.jupiter.api.Assertions.*;

class ProfileManagerEodScheduleTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode calendar(String date, String open, String close) {
        var rows = MAPPER.createArrayNode();
        rows.addObject().put("date", date).put("open", open).put("close", close);
        return rows;
    }

    @Test void regularExitStartsAtConfiguredTimeAndNeverAtOrAfterClose() {
        var date = LocalDate.parse("2026-12-16");
        var session = ProfileManager.parseEodSession(date,
                calendar("2026-12-16", "09:30", "16:00"), "15:45").orElseThrow();
        assertEquals(Instant.parse("2026-12-16T14:30:00Z"), session.open());
        assertEquals(Instant.parse("2026-12-16T20:45:00Z"), session.deadline());
        assertEquals(Instant.parse("2026-12-16T21:00:00Z"), session.close());
        assertEquals(BEFORE_OPEN, ProfileManager.eodPhase(session, session.open().minusSeconds(1)));
        assertEquals(BEFORE_DEADLINE, ProfileManager.eodPhase(session, session.deadline().minusMillis(1)));
        assertEquals(LIQUIDATE, ProfileManager.eodPhase(session, session.deadline()));
        assertEquals(LIQUIDATE, ProfileManager.eodPhase(session, session.close().minusMillis(1)));
        assertEquals(AFTER_CLOSE, ProfileManager.eodPhase(session, session.close()));
    }

    @Test void christmasEveRotationUsesShiftedDeadlineAndCutoff() {
        var session=ProfileManager.parseEodSession(LocalDate.parse("2026-12-24"),
                calendar("2026-12-24","09:30","13:00"),"15:45").orElseThrow();
        assertEquals(Instant.parse("2026-12-24T18:00:00Z"),session.close());
        assertEquals(Instant.parse("2026-12-24T17:45:00Z"),session.deadline());
        assertEquals(Instant.parse("2026-12-24T17:00:00Z"),ProfileManager.rotationCutoff(session,45));
    }

    @Test void earlyClosePreservesConfiguredLeadTime() {
        var date = LocalDate.parse("2026-11-27");
        var session = ProfileManager.parseEodSession(date,
                calendar("2026-11-27", "09:30", "13:00"), "15:45").orElseThrow();
        assertEquals(Instant.parse("2026-11-27T17:45:00Z"), session.deadline());
        assertEquals(Instant.parse("2026-11-27T18:00:00Z"), session.close());
        assertEquals(LIQUIDATE, ProfileManager.eodPhase(session, session.deadline()));
        assertEquals(AFTER_CLOSE, ProfileManager.eodPhase(session, session.close()));
    }

    @Test void daylightSavingTimeUsesNewYorkZone() {
        var date = LocalDate.parse("2026-07-01");
        var session = ProfileManager.parseEodSession(date,
                calendar("2026-07-01", "09:30", "16:00"), "15:30").orElseThrow();
        assertEquals(Instant.parse("2026-07-01T19:30:00Z"), session.deadline());
        assertEquals(Instant.parse("2026-07-01T20:00:00Z"), session.close());
    }

    @Test void unknownCalendarCannotBeMistakenForAClosedDateOrValidExitWindow() {
        var date = LocalDate.parse("2026-12-25");
        assertTrue(ProfileManager.parseEodSession(date, MAPPER.createArrayNode(), "15:45").isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> ProfileManager.parseEodSession(date, MAPPER.createObjectNode(), "15:45"));
        assertThrows(IllegalArgumentException.class,
                () -> ProfileManager.parseEodSession(date, null, "15:45"));
        assertThrows(IllegalArgumentException.class,
                () -> ProfileManager.parseEodSession(date, calendar("2026-12-24", "09:30", "13:00"), "15:45"));
        assertThrows(IllegalArgumentException.class,
                () -> ProfileManager.parseEodSession(date, calendar("2026-12-25", "16:00", "09:30"), "15:45"));
        assertThrows(IllegalArgumentException.class,
                () -> ProfileManager.parseEodSession(date, calendar("2026-12-25", "09:30", "16:00"), "16:00"));
    }

    @Test void brokerClockMustBeFreshOpenAndAgreeOnTheSessionClose() {
        var now = Instant.parse("2026-12-16T20:45:00Z");
        var close = Instant.parse("2026-12-16T21:00:00Z");
        var clock = MAPPER.createObjectNode().put("timestamp", "2026-12-16T15:44:59-05:00")
                .put("next_close", "2026-12-16T16:00:00-05:00").put("is_open", true);
        assertTrue(ProfileManager.eodClockConfirmsOpen(clock, now, close));
        assertFalse(ProfileManager.eodClockConfirmsOpen(clock, now.plusSeconds(31), close));
        assertFalse(ProfileManager.eodClockConfirmsOpen(clock, now, close.minusSeconds(1)));
        assertFalse(ProfileManager.eodClockConfirmsOpen(clock, close, close));
        assertFalse(ProfileManager.eodClockConfirmsOpen(clock.put("is_open", false), now, close));
        assertFalse(ProfileManager.eodClockConfirmsOpen(clock.put("is_open", "true"), now, close));
        assertFalse(ProfileManager.eodClockConfirmsOpen(null, now, close));
        assertFalse(ProfileManager.eodClockConfirmsOpen(clock.put("is_open", true).put("timestamp", "unknown"), now, close));
    }
}
