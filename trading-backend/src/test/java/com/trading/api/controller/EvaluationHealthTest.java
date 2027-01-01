package com.trading.api.controller;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EvaluationHealthTest {
    @Test void onlyCompleteScansCanVerifyAnEvaluation() {
        Map<String,Object> scan=Map.of("status","OBSERVED","partial",false,"lastOutcome","SCANNED","evaluated",15);
        assertTrue(DashboardController.completeEvaluation(scan));
        Map.of("status","DELAYED","partial",true,"lastOutcome","BREAKER_TRIPPED","evaluated",0).forEach((k,v)->{
            var invalid=new HashMap<>(scan);
            invalid.put(k,v);
            assertFalse(DashboardController.completeEvaluation(invalid));
            invalid.remove(k);
            assertFalse(DashboardController.completeEvaluation(invalid));
        });
    }
}
