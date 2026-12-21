package com.flightdelayinsurance.module.finance;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReconciliationMetricsTest {
    @Test void distinguishesSnapshotsAndMissingEvidence() {
        var at=LocalDateTime.of(2025,12,1,0,0);
        var anchor=new FinanceController.Anchor(at,BigDecimal.TEN);
        assertEquals("SNAPSHOT",FinanceController.source(anchor,at));
        assertEquals("DERIVED",FinanceController.source(anchor,at.plusDays(1)));
        assertEquals("MISSING",FinanceController.source(null,at));
        var metrics=new ReconciliationMetrics();
        metrics.record(null);
        metrics.record(new BigDecimal("0.00"));
        metrics.record(new BigDecimal("-0.01"));
        assertEquals(Map.of("checked",2L,"mismatched",1L,"missing",1L),metrics.snapshot());
    }
}
