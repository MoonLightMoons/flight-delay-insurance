package com.flightdelayinsurance.module.finance;

import java.math.BigDecimal;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 仅统计本进程的核对请求，不记录账户、区间或金额。 */
@Component
@Profile("business")
public final class ReconciliationMetrics {
    private long checked, mismatched, missing;

    synchronized void record(BigDecimal difference) {
        if (difference == null) {
            missing++;
            return;
        }
        checked++;
        if (difference.signum() != 0) mismatched++;
    }

    public synchronized Map<String,Long> snapshot() {
        return Map.of("checked",checked,"mismatched",mismatched,"missing",missing);
    }
}
