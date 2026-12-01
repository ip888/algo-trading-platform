package com.trading.earnings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.trading.earnings.EarningsCalendarService.*;

class EarningsCoverageTest {
    private static final Instant NOW = Instant.parse("2026-12-01T15:00:00Z");
    @TempDir Path directory;
    private static class MutableClock extends Clock {
        Instant instant = NOW;
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return instant; }
        void advance(Duration duration) { instant = instant.plus(duration); }
    }
    private CalendarData calendar(Instant generated, Map<String, Set<LocalDate>> symbols) {
        return new CalendarData(symbols, generated, LocalDate.of(2026, 11, 29), LocalDate.of(2027, 3, 1), "test-provider");
    }
    private EarningsCalendarService service(Loader loader, MutableClock clock) {
        return new EarningsCalendarService(loader, 60_000, clock, false);
    }

    @Test void missingConfigurationAndMissingSymbolAreUnknownRatherThanClear() {
        var clock = new MutableClock();
        var absent = service(null, clock).assess("AAPL", NOW, 24, 24);
        assertEquals(CoverageStatus.UNCONFIGURED, absent.coverage());
        assertEquals(BlackoutStatus.UNKNOWN, absent.blackout());
        var loaded = service(now -> calendar(now, Map.of("MSFT", Set.of())), clock);
        assertEquals(CoverageStatus.UNCOVERED, loaded.assess("AAPL", NOW, 24, 24).coverage());
        assertEquals(BlackoutStatus.CLEAR, loaded.assess("MSFT", NOW, 24, 24).blackout());
    }
    @Test void dateOnlyEventCoversWholeAnnouncementDayAndAfterHours() {
        var loaded = service(now -> calendar(now, Map.of("AAPL", Set.of(LocalDate.of(2026, 12, 1)))), new MutableClock());
        assertEquals(BlackoutStatus.BLACKOUT, loaded.assess("AAPL", Instant.parse("2026-12-02T02:00:00Z"), 0, 0).blackout());
        assertEquals(BlackoutStatus.CLEAR, loaded.assess("AAPL", Instant.parse("2026-12-02T05:00:00Z"), 0, 0).blackout());
    }
    @Test void dateOnlyEventUsesNewYorkDstBoundaryRatherThanFixed24Hours() {
        var loaded = service(now -> new CalendarData(Map.of("AAPL", Set.of(LocalDate.of(2026, 11, 1))),
            now, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 12, 31), "test"), new MutableClock());
        assertEquals(BlackoutStatus.BLACKOUT, loaded.assess("AAPL", Instant.parse("2026-11-02T04:30:00Z"), 0, 0).blackout());
        assertEquals(BlackoutStatus.CLEAR, loaded.assess("AAPL", Instant.parse("2026-11-02T05:00:00Z"), 0, 0).blackout());
    }
    @Test void failedRefreshPreservesKnownEventWithoutClaimingStaleCalendarClear() {
        var clock = new MutableClock(); var calls = new AtomicInteger();
        var loaded = service(now -> {
            if (calls.incrementAndGet() > 1) throw new IOException("private URL not logged");
            return calendar(now, Map.of("AAPL", Set.of(LocalDate.of(2026, 12, 1)), "MSFT", Set.of()));
        }, clock);
        assertEquals(BlackoutStatus.CLEAR, loaded.assess("MSFT", NOW, 24, 24).blackout());
        clock.advance(Duration.ofMinutes(2));
        var stale = loaded.assess("MSFT", NOW, 24, 24);
        assertEquals(CoverageStatus.STALE, stale.coverage());
        assertEquals(BlackoutStatus.UNKNOWN, stale.blackout());
        assertEquals(BlackoutStatus.BLACKOUT, loaded.assess("AAPL", NOW, 24, 24).blackout());
        assertEquals(2, calls.get());
    }
    @Test void providerFailureHasGlobalFiveMinuteBackoffAcrossTickers() {
        var clock = new MutableClock(); var calls = new AtomicInteger();
        var loaded = service(now -> { calls.incrementAndGet(); throw new IOException("429"); }, clock);
        for (String ticker : List.of("AAPL", "MSFT", "NVDA", "SPY")) {
            var result = loaded.assess(ticker, NOW, 24, 24);
            assertEquals(CoverageStatus.UNAVAILABLE, result.coverage());
            assertEquals(BlackoutStatus.UNKNOWN, result.blackout());
        }
        assertEquals(1, calls.get());
        clock.advance(Duration.ofMinutes(5));
        loaded.assess("AAPL", NOW, 24, 24);
        assertEquals(2, calls.get());
    }
    @Test void batchCacheIsSharedAndDatesAreImmutable() {
        var clock = new MutableClock(); var calls = new AtomicInteger();
        var loaded = service(now -> { calls.incrementAndGet(); return calendar(now, Map.of("AAPL", Set.of(), "MSFT", Set.of())); }, clock);
        assertEquals(BlackoutStatus.CLEAR, loaded.assess("AAPL", NOW, 24, 24).blackout());
        assertEquals(BlackoutStatus.CLEAR, loaded.assess("MSFT", NOW, 24, 24).blackout());
        assertEquals(1, calls.get());
        assertThrows(UnsupportedOperationException.class, () -> loaded.getEarningsDates("AAPL").add(LocalDate.now()));
    }
    @Test void coverageMustSpanWholeRequestedWindow() {
        var loaded = service(now -> calendar(now, Map.of("AAPL", Set.of())), new MutableClock());
        var outside = loaded.assess("AAPL", Instant.parse("2026-11-29T05:00:00Z"), 24, 24);
        assertEquals(CoverageStatus.OUTSIDE_COVERAGE, outside.coverage());
        assertEquals(BlackoutStatus.UNKNOWN, outside.blackout());
    }
    @Test void futureGeneratedAndOutOfRangeEventSnapshotsAreRejected() {
        var clock = new MutableClock();
        for (CalendarData data : List.of(calendar(NOW.plusSeconds(301), Map.of("AAPL", Set.of())),
            calendar(NOW, Map.of("AAPL", Set.of(LocalDate.of(2027, 4, 1)))))) {
            assertEquals(CoverageStatus.UNAVAILABLE, service(now -> data, clock).assess("AAPL", NOW, 0, 0).coverage());
        }
    }
    @Test void oldImportedTimestampDoesNotBecomeFreshWhenReadNow() {
        var result = service(now -> calendar(NOW.minusSeconds(120), Map.of("AAPL", Set.of())), new MutableClock())
            .assess("AAPL", NOW, 0, 0);
        assertEquals(CoverageStatus.STALE, result.coverage());
        assertEquals(BlackoutStatus.UNKNOWN, result.blackout());
    }
    @Test void strictCsvHandlesQuotedCommaNewlineAndEscapedQuotes() {
        var result = parseCalendarCsv("symbol,name,reportDate\r\nAAPL,\"Apple, Inc.\",2026-12-01\r\nMSFT,\"Microsoft \"\"Co\"\"\nCompany\",2026-12-02\r\n");
        assertEquals(Set.of(LocalDate.of(2026, 12, 1)), result.get("AAPL"));
        assertEquals(Set.of(LocalDate.of(2026, 12, 2)), result.get("MSFT"));
    }
    @Test void invalidAndRateLimitedPayloadCannotBecomeClear() {
        for (String value : List.of("{\"Information\":\"rate limit\"}", "", "symbol,name,reportDate\nAAPL,Apple,bad-date",
            "symbol,name,reportDate\nAAPL,\"Unclosed,2026-12-01", "symbol,name,reportDate\nAAPL,Apple,2026-12-01,extra",
            "symbol,reportDate,reportDate\nAAPL,2026-12-01,2026-12-01"))
            assertThrows(RuntimeException.class, () -> parseCalendarCsv(value));
    }
    @Test void headerOnlyResponseDoesNotCoverAbsentTicker() {
        var loaded = service(now -> calendar(now, parseCalendarCsv("symbol,name,reportDate\n")), new MutableClock());
        var result = loaded.assess("SPY", NOW, 0, 0);
        assertEquals(CoverageStatus.UNCOVERED, result.coverage());
        assertEquals(BlackoutStatus.UNKNOWN, result.blackout());
    }
    @Test void localSnapshotExplicitlyCoversEmptySymbolsButNotOmissions() throws Exception {
        Path file = writeSnapshot("2026-12-01T15:00:00Z", "{\"AAPL\":[\"2026-12-03\"],\"SPY\":[]}");
        var loaded = new EarningsCalendarService("", 60_000, file, new MutableClock(), true);
        assertTrue(loaded.hasConfiguredSource());
        assertTrue(loaded.blocksUnknownEntries());
        assertEquals(BlackoutStatus.CLEAR, loaded.assess("SPY", NOW, 24, 24).blackout());
        assertEquals(BlackoutStatus.UNKNOWN, loaded.assess("QQQ", NOW, 24, 24).blackout());
        assertEquals(BlackoutStatus.BLACKOUT, loaded.assess("AAPL", Instant.parse("2026-12-03T22:00:00Z"), 0, 0).blackout());
    }
    @Test void malformedLocalSnapshotAndSymlinkAreRejected() throws Exception {
        Path file = writeSnapshot("2026-12-01T15:00:00Z", "{\"AAPL\":[\"not-a-date\"]}");
        assertThrows(RuntimeException.class, () -> loadFile(file, NOW));
        Path link = directory.resolve("linked.json"); Files.createSymbolicLink(link, file);
        assertThrows(IOException.class, () -> loadFile(link, NOW));
    }
    @Test void duplicateJsonKeysAndNormalizedSymbolsAreRejected() throws Exception {
        Path exactDuplicate = writeSnapshot("2026-12-01T15:00:00Z", "{\"AAPL\":[],\"AAPL\":[]}");
        assertThrows(IOException.class, () -> loadFile(exactDuplicate, NOW));
        Path normalizedDuplicate = writeSnapshot("2026-12-01T15:00:00Z", "{\"AAPL\":[],\"aapl\":[]}");
        assertThrows(IllegalArgumentException.class, () -> loadFile(normalizedDuplicate, NOW));
    }
    @Test void interruptedRefreshRetainsThreadFlag() {
        try {
            var loaded = service(now -> { throw new InterruptedException(); }, new MutableClock());
            assertEquals(BlackoutStatus.UNKNOWN, loaded.assess("AAPL", NOW, 0, 0).blackout());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
    }
    @Test void responseLimitCancelsSubscriptionBeforeOversizedAllocationIsAccepted() {
        var body = new LimitedBody(); var cancelled = new AtomicBoolean();
        body.onSubscribe(new Flow.Subscription() {
            public void request(long count) { }
            public void cancel() { cancelled.set(true); }
        });
        body.onNext(List.of(ByteBuffer.allocate(8 * 1024 * 1024 + 1)));
        assertTrue(cancelled.get());
        assertTrue(body.getBody().toCompletableFuture().isCompletedExceptionally());
    }
    @Test void unknownPolicyDefaultsToObserveWithoutChangingBlackoutTruth() {
        var loaded = new EarningsCalendarService((Loader) null, 60_000, new MutableClock(), false);
        assertFalse(loaded.blocksUnknownEntries());
        assertFalse(loaded.hasConfiguredSource());
        assertEquals(BlackoutStatus.UNKNOWN, loaded.assess("AAPL", NOW, 24, 24).blackout());
        assertFalse(loaded.isInBlackout("AAPL", NOW, 24, 24));
    }
    @Test void invalidUnknownPolicyCannotSilentlyDisableBlocking() {
        assertFalse(parseUnknownPolicy(null));
        assertFalse(parseUnknownPolicy("OBSERVE"));
        assertTrue(parseUnknownPolicy("block"));
        assertThrows(IllegalArgumentException.class, () -> parseUnknownPolicy("BLOK"));
    }
    @Test void boundedBodyCompletesNormalResponse() {
        var body = new LimitedBody();
        body.onSubscribe(new Flow.Subscription() {
            public void request(long count) { }
            public void cancel() { }
        });
        body.onNext(List.of(ByteBuffer.wrap(new byte[]{1, 2, 3})));
        body.onComplete();
        assertArrayEquals(new byte[]{1, 2, 3}, body.getBody().toCompletableFuture().join());
    }
    private Path writeSnapshot(String generated, String symbols) throws IOException {
        Path file = directory.resolve("calendar.json");
        Files.writeString(file, "{\"schemaVersion\":1,\"source\":\"operator-vetted issuer calendar\",\"generatedAt\":\""+generated
            +"\",\"coverageFrom\":\"2026-11-29\",\"coverageThrough\":\"2027-03-01\",\"symbols\":"+symbols+"}");
        return file;
    }
}
