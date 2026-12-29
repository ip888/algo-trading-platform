package com.trading.analysis;

import com.trading.api.model.Bar;
import com.trading.filters.MarketHoursFilter;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** Independent realized-risk screen. Never supplies a synthetic VIX or execution price. */
final class SpyVolatility {
    private SpyVolatility() {}
    private static final ZoneId ET = ZoneId.of("America/New_York");
    static final int DAYS = 14, RETURNS = 10, REQUEST = RETURNS + 2;
    private static final double ANNUAL_STRESS = 0.25;
    record Reading(Bar last, boolean stressed) {}

    static boolean current(Bar bar, Instant now) {
        return bar != null && !bar.timestamp().isAfter(now.minusSeconds(60))
                && bar.timestamp().isAfter(now.minusSeconds(120));
    }

    static boolean valid(Bar b) {
        return b != null && b.timestamp() != null && b.volume() > 0
                && b.low() > 0 && Double.isFinite(b.high())
                && b.low() <= Math.min(b.open(), b.close())
                && b.high() >= Math.max(b.open(), b.close());
    }

    private static boolean tradingDay(LocalDate date) {
        return date.getDayOfWeek().getValue() < 6 && !MarketHoursFilter.isNyseHoliday(date)
                && !date.equals(LocalDate.of(2025, 1, 9));
    }

    static List<Bar> completedHistory(List<Bar> bars, Instant now) {
        int end = bars.size();
        if (end <= DAYS) return List.of();
        var last = bars.getLast();
        if (last == null || last.timestamp() == null || last.timestamp().isAfter(now)) return List.of();
        if (last.timestamp().atZone(ET).toLocalDate().equals(now.atZone(ET).toLocalDate())) end--;
        return end <= DAYS ? List.of() : List.copyOf(bars.subList(end - DAYS - 1, end));
    }

    static boolean validHistory(List<Bar> daily, Instant now) {
        if (daily == null || daily.size() < DAYS + 1) return false;
        var day = now.atZone(ET).toLocalDate();
        if (!tradingDay(day)) return false;
        for (int i = 1; i <= DAYS + 1; i++) {
            do { day = day.minusDays(1); } while (!tradingDay(day));
            var b = daily.get(daily.size() - i);
            if (!valid(b) || !b.timestamp().atZone(ET).toLocalDate().equals(day)) return false;
        }
        return true;
    }

    static boolean inWindow(Instant now) {
        var et = now.atZone(ET);
        var open = et.toLocalDate().atTime(9, 30).atZone(ET).toInstant();
        return et.getHour() < 16 && !now.isBefore(open.plusSeconds((RETURNS + 1) * 60L));
    }

    static boolean oneMinuteBehind(List<Bar> daily, List<Bar> minutes, Instant now) {
        if (minutes == null || minutes.isEmpty() || !inWindow(now)) return false;
        var tail = minutes.getLast();
        if (tail == null || !now.truncatedTo(ChronoUnit.MINUTES).minusSeconds(120).equals(tail.timestamp()))
            return false;
        // This result is only a reason to fetch again, never a trading input.
        return assess(daily, minutes, now.minusSeconds(60)) != null;
    }

    static Reading assess(List<Bar> daily, List<Bar> minutes, Instant now) {
        if (!validHistory(daily, now) || minutes == null || minutes.size() < RETURNS + 1
                || minutes.size() > REQUEST) return null;
        if (!inWindow(now)) return null; // Live calendar separately enforces early closes.
        var edge = now.truncatedTo(ChronoUnit.MINUTES);

        // Only the immediately preceding completed minute can end the window.
        int end = minutes.size() - 1;
        var tail = minutes.get(end);
        if (tail == null || tail.timestamp() == null) return null;
        if (edge.equals(tail.timestamp())) end--; // discard a forming minute
        if (end < RETURNS) return null;
        var last = minutes.get(end);
        if (!valid(last) || !current(last, now)) return null;

        var window = daily.subList(daily.size() - DAYS - 1, daily.size());
        double atr = AtrCalculator.atr(window, DAYS);
        double previousClose = window.getLast().close();
        if (!(atr > 0) || !Double.isFinite(atr)) return null;
        double dailySquares = 0;
        for (int i = 1; i < window.size(); i++) {
            double r = Math.log(window.get(i).close() / window.get(i - 1).close());
            dailySquares += r * r;
        }
        double minuteSquares = 0;
        double displacement = 0, largestRange = 0;
        for (int i = end - RETURNS; i <= end; i++) {
            var b = minutes.get(i);
            if (!valid(b) || !edge.minusSeconds((end - i + 1) * 60L).equals(b.timestamp())) return null;
            displacement = Math.max(displacement, Math.max(Math.abs(b.high() - previousClose),
                    Math.abs(b.low() - previousClose)));
            largestRange = Math.max(largestRange, b.high() - b.low());
            if (i > end - RETURNS) {
                double prior = minutes.get(i - 1).close();
                double r = Math.log(b.close() / prior);
                minuteSquares += r * r;
                largestRange = Math.max(largestRange, Math.max(b.high() - prior, prior - b.low()));
            }
        }
        if (!(minuteSquares > 0) || !Double.isFinite(minuteSquares) || !Double.isFinite(dailySquares))
            return null;
        // RMS log returns on their respective time scales, without treating them
        // as implied volatility. Both gap and range stress override ordinary trends.
        boolean stress = Math.sqrt(minuteSquares * 390 * 252 / RETURNS) >= ANNUAL_STRESS
                || Math.sqrt(dailySquares * 252 / DAYS) >= ANNUAL_STRESS
                || atr / previousClose >= 0.025 || displacement >= 1.5 * atr || largestRange >= 0.5 * atr;
        return new Reading(last, stress);
    }
}
