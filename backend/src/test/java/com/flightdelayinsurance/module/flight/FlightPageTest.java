package com.flightdelayinsurance.module.flight;

import com.flightdelayinsurance.common.Page;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.LocalDate;
import java.util.Map;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class FlightPageTest {
    @Test void onlyNumberSearchDrivesFromIdentity() {
        for (boolean numbered : new boolean[]{false,true}) {
            var db=mock(JdbcTemplate.class);
            var filters=numbered ? Map.of("cursor","","flightNumber","1234","sortOrder","desc") : Map.of("cursor","");
            new FlightQuery(db).list(filters,LocalDate.of(2025,12,1),LocalDate.of(2026,1,1),new Page(1,12));
            var calls=mockingDetails(db).getInvocations();
            assertEquals(1,calls.size());
            String sql=calls.iterator().next().getArgument(0);
            assertEquals(numbered,sql.contains("flight_identity i STRAIGHT_JOIN flight_schedule f"));
            assertTrue(sql.contains(numbered ? "ORDER BY i.flight_date desc,i.flight_id desc LIMIT" :
                    "ORDER BY f.flight_date asc,f.flight_id asc LIMIT"));
        }
    }
}
