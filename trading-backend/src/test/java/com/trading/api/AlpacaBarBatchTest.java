package com.trading.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AlpacaBarBatchTest {
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private static final Instant OPEN = Instant.parse("2026-06-01T13:30:00Z");
    private static String row(int offset) {
        return "{\"t\":\""+OPEN.plusSeconds(offset)+"\",\"o\":10,\"h\":11,\"l\":9,\"c\":10,\"v\":5}";
    }
    @Test void perSymbolOrderAcrossPagesAndInclusiveCutoff() throws Exception {
        var urls = new ArrayList<String>();
        var batch = AlpacaBarBatch.fetch(List.of("BBB","AAA","AAA"),"1Min",OPEN,OPEN.plusSeconds(120),
                mapper,url -> {
                    urls.add(url);
                    if (urls.size()==1)
                        return "{\"bars\":{\"AAA\":["+row(0)+"]},\"next_page_token\":\"x+/=\"}";
                    return "{\"bars\":{\"AAA\":["+row(60)+"],\"BBB\":["+row(0)+"]},\"next_page_token\":null}";
                });
        assertEquals(2,urls.size());
        assertTrue(urls.getFirst().contains("symbols=AAA%2CBBB&feed=iex"));
        assertTrue(urls.getFirst().contains("end=2026-06-01T13%3A31%3A59Z"));
        assertTrue(urls.getLast().endsWith("page_token=x%2B%2F%3D"));
        assertEquals(OPEN.plusSeconds(60),batch.get("AAA").getLast().timestamp());
        assertEquals(1,batch.get("BBB").size());
    }
    @Test void repeatedTokenNeverReturnsPartialResults() {
        assertThrows(IllegalStateException.class,() -> AlpacaBarBatch.fetch(List.of("AAA"),"5Min",
                OPEN,OPEN.plusSeconds(300),mapper,url -> "{\"bars\":{},\"next_page_token\":\"same\"}"));
    }
    @Test void invalidSymbolsAndIncompleteCandlesStayIsolated() throws Exception {
        var data = AlpacaBarBatch.fetch(List.of("A","B","C","D"),"5Min",OPEN,OPEN.plusSeconds(300),mapper,
                url -> "{\"bars\":{\"A\":["+row(0)+","+row(0)+"],\"B\":["+row(300)
                        +"],\"C\":["+row(0)+"],\"D\":["+row(60)+"],\"Z\":["+row(0)+"]}}");
        assertEquals(Set.of("C"),data.keySet());
        assertThrows(IllegalArgumentException.class, () -> AlpacaBarBatch.fetch(List.of("A&feed=x"),
                "5Min",OPEN,OPEN.plusSeconds(300),mapper,url -> fail("unexpected network read")));
    }
}
