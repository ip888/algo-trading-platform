package com.trading.earnings;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** Date-only calendar. Unknown/stale data never imply verified clear coverage. */
public final class EarningsCalendarService {
    private static final Logger logger = LoggerFactory.getLogger(EarningsCalendarService.class);
    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final Duration RETRY = Duration.ofMinutes(5);
    public enum CoverageStatus { FRESH, STALE, UNCONFIGURED, UNAVAILABLE, UNCOVERED, OUTSIDE_COVERAGE }
    public enum BlackoutStatus { BLACKOUT, CLEAR, UNKNOWN }
    public record CachedEntry(Set<LocalDate> dates, Instant fetchedAt) {
        public CachedEntry { dates = Set.copyOf(dates); }
    }
    public record Assessment(BlackoutStatus blackout, CoverageStatus coverage, Set<LocalDate> dates,
                             Instant fetchedAt, LocalDate coverageFrom, LocalDate coverageThrough, String source) {
        public Assessment { dates = Set.copyOf(dates); }
    }
    record CalendarData(Map<String, Set<LocalDate>> symbols, Instant generatedAt,
                        LocalDate from, LocalDate through, String source) {
        CalendarData {
            Map<String, Set<LocalDate>> copy = new HashMap<>();
            symbols.forEach((symbol, dates) -> {
                String key = normalize(symbol);
                if (key.isEmpty() || copy.putIfAbsent(key, Set.copyOf(dates)) != null)
                    throw new IllegalArgumentException("Invalid or duplicate covered symbol");
            });
            symbols = Map.copyOf(copy);
        }
    }
    @FunctionalInterface interface Loader { CalendarData load(Instant now) throws Exception; }
    private final long cacheTtlMs;
    private final Clock clock;
    private final Loader loader;
    private final boolean blockUnknownEntries;
    private final Map<String, CoverageStatus> reportedUnknown = new HashMap<>();
    private CalendarData snapshot;
    private Instant nextRefresh = Instant.MIN;
    private CoverageStatus availability;

    public EarningsCalendarService(String apiKey, long ttl) {
        this(apiKey, ttl, configuredFile(), Clock.systemUTC(),
            parseUnknownPolicy(System.getenv("EARNINGS_UNKNOWN_POLICY")));
    }
    /** A vetted operator file takes precedence; never log its path or API credentials. */
    public EarningsCalendarService(String apiKey, long ttl, Path file, Clock clock, boolean blockUnknown) {
        this(file != null ? now -> loadFile(file, now)
            : apiKey == null || apiKey.isBlank() ? null : apiLoader(apiKey), ttl, clock, blockUnknown);
    }
    EarningsCalendarService(Loader loader, long ttl, Clock clock, boolean blockUnknown) {
        if (ttl <= 0) throw new IllegalArgumentException("Earnings TTL must be positive");
        this.loader = loader; this.cacheTtlMs = ttl; this.clock = clock;
        this.blockUnknownEntries = blockUnknown;
        availability = loader == null ? CoverageStatus.UNCONFIGURED : CoverageStatus.UNAVAILABLE;
    }
    /** Explicitly covered seed/test symbols; absent symbols remain unknown. */
    public EarningsCalendarService(Map<String, Set<LocalDate>> seed, long ttl) {
        this((Loader) null, ttl, Clock.systemUTC(), false);
        Instant now = clock.instant();
        snapshot = new CalendarData(seed, now, LocalDate.MIN, LocalDate.MAX, "seed");
        nextRefresh = now.plusMillis(ttl); availability = CoverageStatus.FRESH;
    }
    private static Path configuredFile() {
        String value = System.getenv("EARNINGS_CALENDAR_FILE");
        return value == null || value.isBlank() ? null : Path.of(value);
    }
    static boolean parseUnknownPolicy(String value) {
        if (value == null || value.isBlank() || "OBSERVE".equalsIgnoreCase(value)) return false;
        if ("BLOCK".equalsIgnoreCase(value)) return true;
        throw new IllegalArgumentException("EARNINGS_UNKNOWN_POLICY must be OBSERVE or BLOCK");
    }
    public boolean blocksUnknownEntries() { return blockUnknownEntries; }
    public boolean hasConfiguredSource() { return loader != null; }

    private synchronized void refresh() {
        Instant now = clock.instant();
        if (loader == null || now.isBefore(nextRefresh)) return;
        nextRefresh = now.plus(RETRY);
        try {
            CalendarData fresh = loader.load(now);
            validate(fresh, now);
            snapshot = fresh; availability = CoverageStatus.FRESH;
            nextRefresh = fresh.generatedAt().plusMillis(cacheTtlMs);
            if (!nextRefresh.isAfter(now)) nextRefresh = now.plus(RETRY);
            reportedUnknown.clear();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            availability = snapshot == null ? CoverageStatus.UNAVAILABLE : CoverageStatus.STALE;
            logger.warn("Earnings refresh interrupted; coverage is unknown");
        } catch (Exception e) {
            availability = snapshot == null ? CoverageStatus.UNAVAILABLE : CoverageStatus.STALE;
            // Exception text can contain an API key, response body or private file path.
            logger.warn("Earnings refresh failed ({}); coverage is unknown", e.getClass().getSimpleName());
        }
    }
    public synchronized Assessment assess(String symbol, Instant at, int before, int after) {
        if (at == null || before < 0 || after < 0)
            throw new IllegalArgumentException("Valid earnings time and windows required");
        String key = normalize(symbol);
        refresh();
        CalendarData data = snapshot;
        Set<LocalDate> dates = data == null ? Set.of() : data.symbols().getOrDefault(key, Set.of());
        CoverageStatus status = availability;
        Instant now = clock.instant();
        if (data != null) {
            if (status == CoverageStatus.FRESH && (!now.isBefore(data.generatedAt().plusMillis(cacheTtlMs))
                    || now.isBefore(data.generatedAt().minusSeconds(300)))) status = CoverageStatus.STALE;
            if (status == CoverageStatus.FRESH && !data.symbols().containsKey(key)) status = CoverageStatus.UNCOVERED;
            LocalDate neededFrom = at.minus(Duration.ofHours(after)).atZone(NY).toLocalDate();
            LocalDate neededThrough = at.plus(Duration.ofHours(before)).atZone(NY).toLocalDate();
            if (status == CoverageStatus.FRESH && (neededFrom.isBefore(data.from()) || neededThrough.isAfter(data.through())))
                status = CoverageStatus.OUTSIDE_COVERAGE;
        }
        boolean blackout = false;
        for (LocalDate day : dates) {
            // No reliable release time: include the whole NY day, including after-hours.
            Instant start = day.atStartOfDay(NY).toInstant().minus(Duration.ofHours(before));
            Instant end = day.plusDays(1).atStartOfDay(NY).toInstant().plus(Duration.ofHours(after));
            if (!at.isBefore(start) && at.isBefore(end)) { blackout = true; break; }
        }
        BlackoutStatus decision = blackout ? BlackoutStatus.BLACKOUT
            : status == CoverageStatus.FRESH ? BlackoutStatus.CLEAR : BlackoutStatus.UNKNOWN;
        if (decision == BlackoutStatus.UNKNOWN && reportedUnknown.put(key, status) != status)
            logger.warn("Earnings coverage for {} is {}; unknown-entry policy={}", key, status,
                blockUnknownEntries ? "BLOCK" : "OBSERVE");
        return new Assessment(decision, status, dates, data == null ? null : data.generatedAt(),
            data == null ? null : data.from(), data == null ? null : data.through(), data == null ? "none" : data.source());
    }
    /** Compatibility only: false does not imply verified coverage. */
    public boolean isInBlackout(String symbol, Instant at, int before, int after) {
        return symbol != null && !symbol.isBlank() && assess(symbol, at, before, after).blackout() == BlackoutStatus.BLACKOUT;
    }
    public Set<LocalDate> getEarningsDates(String symbol) { return assess(symbol, clock.instant(), 0, 0).dates(); }
    public synchronized void clearCache() {
        snapshot = null; nextRefresh = Instant.MIN; reportedUnknown.clear();
        availability = loader == null ? CoverageStatus.UNCONFIGURED : CoverageStatus.UNAVAILABLE;
    }
    public synchronized Map<String, CachedEntry> snapshotCache() {
        Map<String, CachedEntry> result = new HashMap<>();
        if (snapshot != null) snapshot.symbols().forEach((symbol, dates) ->
            result.put(symbol, new CachedEntry(dates, snapshot.generatedAt())));
        return result;
    }
    private static String normalize(String symbol) {
        if (symbol == null || !symbol.trim().matches("[A-Za-z0-9][A-Za-z0-9.\\-]{0,19}")) return "";
        return symbol.trim().toUpperCase(Locale.ROOT);
    }
    private static void validate(CalendarData data, Instant now) {
        if (data == null || data.generatedAt() == null || data.generatedAt().isAfter(now.plusSeconds(300))
            || data.from() == null || data.through() == null || data.from().isAfter(data.through())
            || data.source() == null || data.source().isBlank() || data.source().length() > 200)
            throw new IllegalArgumentException("Invalid earnings metadata");
        for (var entry : data.symbols().entrySet())
            if (entry.getValue().stream().anyMatch(d -> d.isBefore(data.from()) || d.isAfter(data.through())))
                throw new IllegalArgumentException("Event outside declared coverage");
    }
    /** Enforce a byte limit while receiving, not only after allocation. */
    static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int received;
        private boolean failed;
        public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        public void onSubscribe(Flow.Subscription value) { subscription = value; delegate.onSubscribe(value); }
        public void onNext(List<ByteBuffer> buffers) {
            if (failed) return;
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_BYTES - received) {
                    failed = true; subscription.cancel(); delegate.onError(new IOException("Calendar body too large")); return;
                }
                received += buffer.remaining();
            }
            delegate.onNext(buffers);
        }
        public void onError(Throwable error) { if (!failed) { failed = true; delegate.onError(error); } }
        public void onComplete() { if (!failed) delegate.onComplete(); }
    }
    private static Loader apiLoader(String key) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
        return now -> {
            // One full batch per refresh avoids multiplying quota use by ticker count.
            URI uri = URI.create("https://www.alphavantage.co/query?function=EARNINGS_CALENDAR&horizon=3month&apikey="
                + URLEncoder.encode(key, StandardCharsets.UTF_8));
            var pending = client.sendAsync(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET().build(),
                info -> new LimitedBody());
            try {
                var response = pending.get(20, TimeUnit.SECONDS);
                if (response.statusCode() != 200) throw new IOException("Calendar HTTP failure");
                var symbols = parseCalendarCsv(new String(response.body(), StandardCharsets.UTF_8));
                LocalDate start = now.atZone(NY).toLocalDate();
                return new CalendarData(symbols, now, start, start.plusMonths(3), "alpha-vantage");
            } finally { pending.cancel(true); }
        };
    }
    /** Source records operator-vetted provenance, not a guarantee from the vendor. */
    static CalendarData loadFile(Path file, Instant now) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_BYTES)
            throw new IOException("Calendar file unavailable");
        byte[] bytes;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) { bytes = input.readNBytes(MAX_BYTES + 1); }
        if (bytes.length > MAX_BYTES) throw new IOException("Calendar file too large");
        JsonNode root = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(bytes);
        if (root == null || !root.path("schemaVersion").isInt() || root.path("schemaVersion").asInt(-1) != 1 || !root.path("symbols").isObject())
            throw new IllegalArgumentException("Unsupported earnings snapshot schema");
        Map<String, Set<LocalDate>> symbols = new HashMap<>();
        root.path("symbols").fields().forEachRemaining(entry -> {
            if (!entry.getValue().isArray()) throw new IllegalArgumentException("Calendar dates must be arrays");
            Set<LocalDate> dates = new HashSet<>();
            entry.getValue().forEach(value -> {
                if (!value.isTextual()) throw new IllegalArgumentException("Calendar dates must be ISO dates");
                dates.add(LocalDate.parse(value.asText()));
            });
            symbols.put(entry.getKey(), dates);
        });
        CalendarData data = new CalendarData(symbols, Instant.parse(root.path("generatedAt").asText()),
            LocalDate.parse(root.path("coverageFrom").asText()), LocalDate.parse(root.path("coverageThrough").asText()),
            root.path("source").asText());
        validate(data, now);
        return data;
    }
    static Map<String, Set<LocalDate>> parseCalendarCsv(String csv) {
        List<List<String>> rows = csvRows(csv);
        if (rows.isEmpty()) throw new IllegalArgumentException("Calendar CSV header missing");
        List<String> header = rows.getFirst();
        int symbolIndex = header.indexOf("symbol"), dateIndex = header.indexOf("reportDate");
        if (symbolIndex < 0 || dateIndex < 0 || new HashSet<>(header).size() != header.size())
            throw new IllegalArgumentException("Calendar CSV schema missing or duplicated");
        Map<String, Set<LocalDate>> symbols = new HashMap<>();
        for (int i = 1; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.stream().allMatch(String::isBlank)) continue;
            if (row.size() != header.size()) throw new IllegalArgumentException("Malformed calendar row");
            String symbol = normalize(row.get(symbolIndex));
            if (symbol.isEmpty()) throw new IllegalArgumentException("Invalid calendar symbol");
            symbols.computeIfAbsent(symbol, ignored -> new HashSet<>()).add(LocalDate.parse(row.get(dateIndex).trim()));
        }
        return symbols;
    }
    private static List<List<String>> csvRows(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        if (csv.charAt(0) == '\ufeff') csv = csv.substring(1);
        List<List<String>> rows = new ArrayList<>(); List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder(); boolean quoted = false, closed = false;
        for (int i = 0; i < csv.length(); i++) {
            char c = csv.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < csv.length() && csv.charAt(i + 1) == '"') { field.append('"'); i++; }
                else if (c == '"') { quoted = false; closed = true; }
                else field.append(c);
            } else if (c == '"' && field.isEmpty() && !closed) quoted = true;
            else if (c == ',' || c == '\n' || c == '\r') {
                row.add(field.toString()); field.setLength(0); closed = false;
                if (c != ',') {
                    rows.add(row); row = new ArrayList<>();
                    if (c == '\r' && i + 1 < csv.length() && csv.charAt(i + 1) == '\n') i++;
                }
            } else {
                if (closed || c == '"') throw new IllegalArgumentException("Malformed CSV quoting");
                field.append(c);
            }
        }
        if (quoted) throw new IllegalArgumentException("Unclosed CSV quote");
        if (!field.isEmpty() || !row.isEmpty() || closed) { row.add(field.toString()); rows.add(row); }
        return rows;
    }
    /** Tolerant historical test hook; production ingestion above rejects partial snapshots. */
    static Set<LocalDate> parseCsv(String csv) {
        Set<LocalDate> dates = new HashSet<>();
        if (csv == null || csv.isBlank()) return dates;
        List<List<String>> rows;
        try { rows = csvRows(csv); } catch (RuntimeException e) { return dates; }
        if (rows.isEmpty()) return dates;
        int index = rows.getFirst().indexOf("reportDate");
        if (index < 0) return dates;
        for (int i = 1; i < rows.size(); i++) {
            try { dates.add(LocalDate.parse(rows.get(i).get(index).trim())); }
            catch (RuntimeException ignored) { }
        }
        return dates;
    }
}
