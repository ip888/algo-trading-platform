package com.trading.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.api.model.Bar;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** Bounded read of the same IEX feed as single-symbol requests.
 * An unfinished page chain must never look like a complete scan. */
final class AlpacaBarBatch {
    @FunctionalInterface interface Page { String get(String url) throws Exception; }
    private static String encode(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    static Map<String,List<Bar>> fetch(Collection<String> input, String frame, Instant start, Instant through,
                                       ObjectMapper mapper, Page http) throws Exception {
        int seconds = switch(frame) {
            case "1Min" -> 60;
            case "5Min" -> 300;
            default -> throw new IllegalArgumentException("Unsupported batch interval");
        };
        var symbols = new TreeSet<>(input);
        if (symbols.isEmpty()) return Map.of();
        if (symbols.size()>64 || symbols.stream().anyMatch(s -> !s.matches("[A-Z][A-Z0-9.\\-]{0,14}"))
                || start.getNano()!=0 || through.getNano()!=0
                || start.getEpochSecond()%seconds!=0 || through.getEpochSecond()%seconds!=0
                || !through.isAfter(start) || through.isAfter(start.plusSeconds(390L*60)))
            throw new IllegalArgumentException("Invalid scan window");
        String url = "https://data.alpaca.markets/v2/stocks/bars?symbols="+encode(String.join(",",symbols))
                +"&feed=iex&adjustment=raw&sort=asc&limit=10000&timeframe="+frame
                +"&start="+encode(start.toString())+"&end="+encode(through.minusSeconds(1).toString());
        Set<String> tokens = new HashSet<>(), invalid = new HashSet<>();
        Map<String,List<Bar>> result = new HashMap<>();
        String next = url;
        for (int page=0;page<5;page++) {
            var root = mapper.readTree(http.get(next));
            var data = root.path("bars");
            if (!data.isObject()) throw new IllegalStateException("Missing batch payload");
            for (var symbol : symbols) {
                if (!data.has(symbol) || invalid.contains(symbol)) continue;
                try {
                    if (!data.path(symbol).isArray()) throw new IllegalArgumentException();
                    var series = result.computeIfAbsent(symbol, key -> new ArrayList<>());
                    for (var item : data.path(symbol)) {
                        Bar b = mapper.treeToValue(item,Bar.class);
                        var at = b.timestamp();
                        if (at == null || at.getNano()!=0 || at.getEpochSecond()%seconds!=0
                                || at.isBefore(start) || at.plusSeconds(seconds).isAfter(through)
                                || (!series.isEmpty() && !at.isAfter(series.getLast().timestamp()))
                                || b.volume()<=0 || !(b.low()>0 && b.low()<=Math.min(b.open(),b.close())
                                && Math.max(b.open(),b.close())<=b.high() && Double.isFinite(b.high())))
                            throw new IllegalArgumentException();
                        series.add(b);
                    }
                } catch (java.io.IOException | RuntimeException malformed) {
                    result.remove(symbol);
                    invalid.add(symbol);
                }
            }
            var token = root.get("next_page_token");
            if (token==null || token.isNull()) {
                result.replaceAll((k,v) -> List.copyOf(v));
                return Map.copyOf(result);
            }
            if (!token.isTextual() || token.asText().isBlank() || !tokens.add(token.asText()))
                throw new IllegalStateException("Invalid pagination chain");
            next = url+"&page_token="+encode(token.asText());
        }
        throw new IllegalStateException("Incomplete batch");
    }
}
