package com.trading.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IdleSessionEvidenceTest {
    @Test void onlyCompleteEmptyDayAndStableAccountQualify() {
        var mapper = new ObjectMapper();
        var a = mapper.createObjectNode().put("id", "acct").put("status", "ACTIVE")
                .put("account_blocked", false).put("trading_blocked", false)
                .put("last_equity", "1000.00").put("equity", "1000").put("cash", "1000");
        var empty = mapper.createArrayNode();
        var nonempty = mapper.createArrayNode().add("evidence");
        assertTrue(AlpacaClient.idleEvidence(a, a, empty, empty));
        assertFalse(AlpacaClient.idleEvidence(a, a, nonempty, empty));
        assertFalse(AlpacaClient.idleEvidence(a, a, empty, nonempty));
        assertFalse(AlpacaClient.idleEvidence(a, a, null, empty));
        assertFalse(AlpacaClient.idleEvidence(a, a, empty, mapper.createObjectNode()));
        assertFalse(AlpacaClient.idleEvidence(a, a.deepCopy().put("id", "other"), empty, empty));
        assertFalse(AlpacaClient.idleEvidence(a, a.deepCopy().put("trading_blocked", true), empty, empty));
        for (String key : java.util.List.of("equity", "cash", "last_equity")) {
            assertFalse(AlpacaClient.idleEvidence(a, a.deepCopy().put(key, "1000.00000000000001"), empty, empty));
        }
    }
}
