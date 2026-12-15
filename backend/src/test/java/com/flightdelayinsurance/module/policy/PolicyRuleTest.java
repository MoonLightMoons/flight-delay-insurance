package com.flightdelayinsurance.module.policy;

import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.service.PolicyRule;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class PolicyRuleTest {
    private final Instant departure = Instant.parse("2027-01-09T12:30:00Z");

    @Test void excludesCutoffAndClosedFlights() {
        assertDoesNotThrow(() -> PolicyRule.checkSale("ACTIVE", "SCHEDULED", departure, 120,
                Instant.parse("2027-01-09T10:29:59.999Z")));
        assertThrows(BusinessException.class, () -> PolicyRule.checkSale("ACTIVE", "SCHEDULED",
                departure, 120, Instant.parse("2027-01-09T10:30:00Z")));
        for (String status : new String[]{"DEPARTED", "ARRIVED", "CANCELLED", "DIVERTED"}) {
            assertThrows(BusinessException.class, () -> PolicyRule.checkSale("ACTIVE", status,
                    departure, 120, departure.minusSeconds(20000)));
        }
        assertThrows(BusinessException.class, () -> PolicyRule.checkSale("INACTIVE", "SCHEDULED",
                departure, 120, departure.minusSeconds(20000)));
    }

    @Test void rejectsAmbiguousLocalTimes() {
        assertEquals(departure, PolicyRule.utc("2027-01-09T06:30", "America/Chicago"));
        for (String local : new String[]{"2026-11-01T01:30","2026-03-08T02:30"}) {
            assertThrows(BusinessException.class, () -> PolicyRule.utc(local, "America/Chicago"));
        }
        assertThrows(BusinessException.class, () -> PolicyRule.utc("2027-01-09T06:30", null));
    }
}
