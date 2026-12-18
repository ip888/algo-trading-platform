package com.trading.api.controller;

import java.util.HashMap;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DashboardControllerCapitalReserveTest {
    @Test void reportsConfiguredFractionAndWhetherReserveIsEnabled() {
        var status = new HashMap<String,Object>();
        DashboardController.putCapitalReserveStatus(status, 0.01);
        assertEquals(0.01, status.get("capitalReservePercent"));
        assertEquals(true, status.get("capitalReserveEnabled"));
        DashboardController.putCapitalReserveStatus(status, 0.0);
        assertEquals(0.0, status.get("capitalReservePercent"));
        assertEquals(false, status.get("capitalReserveEnabled"));
    }
}
