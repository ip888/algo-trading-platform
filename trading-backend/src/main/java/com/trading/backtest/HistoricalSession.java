package com.trading.backtest;

import com.trading.filters.MarketHoursFilter;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Set;

/** Offline NYSE equity hours. Never infer the close from a tape's last (possibly missing) bar. */
record HistoricalSession(Instant open, Instant close) {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final LocalTime OPEN = LocalTime.of(9, 30);
    private static final LocalTime CLOSE = LocalTime.of(16, 0);

    // NYSE Group 2025–2027 Holiday and Early Closings Calendar (cash equities).
    // https://www.nyse.com/markets/hours-calendars
    private static final Set<LocalDate> HALF_DAYS = Set.of(
        LocalDate.of(2025, 7, 3), LocalDate.of(2025, 11, 28), LocalDate.of(2025, 12, 24),
        LocalDate.of(2026, 11, 27), LocalDate.of(2026, 12, 24), LocalDate.of(2027, 11, 26));

    static boolean covered(Instant instant) {
        int year = instant.atZone(ET).getYear();
        return year >= 2025 && year <= 2027;
    }

    static HistoricalSession at(Instant instant) {
        var date = instant.atZone(ET).toLocalDate();

        var start = date.atTime(OPEN).atZone(ET).toInstant();
        if (date.getDayOfWeek().getValue() > 5 || MarketHoursFilter.isNyseHoliday(date)
                || date.equals(LocalDate.of(2025, 1, 9))) { // National day of mourning
            return new HistoricalSession(start, start);
        }
        var end = HALF_DAYS.contains(date) ? LocalTime.of(13, 0) : CLOSE;
        return new HistoricalSession(start, date.atTime(end).atZone(ET).toInstant());
    }

    boolean containsBar(Instant start, Instant end) {
        return !start.isBefore(open) && end.isAfter(start) && !end.isAfter(close);
    }

    boolean isOpen(Instant now) {
        return !now.isBefore(open) && now.isBefore(close);
    }

    // ProfileManager.parseEodSession preserves the configured lead time on early closes.
    Instant deadline(String configuredExit) {
        var configured = LocalTime.parse(configuredExit);
        if (configured.isBefore(OPEN) || !configured.isBefore(CLOSE)) {
            throw new IllegalArgumentException("EOD exit must be within regular market hours");
        }
        var deadline = close.minus(Duration.between(configured, CLOSE));
        return deadline.isBefore(open) ? open : deadline;
    }

    boolean entryCutoffReached(Instant now, String configuredExit, int cutoffMinutes) {
        return !now.isBefore(deadline(configuredExit).minus(Duration.ofMinutes(Math.max(0, cutoffMinutes))));
    }
}
