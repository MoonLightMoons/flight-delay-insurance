package com.flightdelayinsurance.module.policy;

import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.demo.PolicyController;
import com.flightdelayinsurance.module.policy.service.PolicyRule;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PolicyFlightTest {
    private Map<String,Object> atl(String local) {
        return new HashMap<>(Map.of("flightNo","AA9901", "departureLocal",local,
                "originTimeZone","America/New_York"));
    }

    private List<?> options(List<Map<String,Object>> records) {
        JdbcTemplate db=mock(JdbcTemplate.class);
        when(db.queryForList(anyString())).thenReturn(records);
        var endpoint=new PolicyController(null,null,db,null,null);
        var result=(Map<?,?>) endpoint.demo().data();
        return (List<?>) result.get("flights");
    }

    @Test void pageAndIssuanceUseSameInstantInBothSeasons() {
        for (var pair : Map.of("2027-01-15","14:00:00Z", "2027-07-15","13:00:00Z").entrySet()) {
            String local=pair.getKey()+"T09:00:00.000000";
            var flight=(Map<?,?>) options(List.of(atl(local))).getFirst();
            Instant departure=PolicyRule.utc(local,"America/New_York");
            assertEquals(pair.getKey()+"T"+pair.getValue(),flight.get("scheduledDepartureUtc"));
            Instant cutoff=Instant.parse((String)flight.get("scheduledDepartureUtc")).minusSeconds(7200);
            assertDoesNotThrow(()->PolicyRule.checkSale("ACTIVE","SCHEDULED",departure,120,cutoff.minusMillis(1)));
            assertThrows(BusinessException.class,()->PolicyRule.checkSale("ACTIVE","SCHEDULED",departure,120,cutoff));
        }
    }

    @Test void excludesUnknownZonesAndDstGapsWithoutHidingOtherFlights() {
        var unknown=atl("2027-01-15T09:00");
        unknown.remove("originTimeZone");
        var rows=options(List.of(unknown,atl("2027-03-14T02:30"),atl("2027-11-07T01:30"),atl("2027-07-15T09:00")));
        assertEquals(1,rows.size());
        assertEquals("2027-07-15T13:00:00Z",((Map<?,?>)rows.getFirst()).get("scheduledDepartureUtc"));
    }
}
