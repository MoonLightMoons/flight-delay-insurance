package com.flightdelayinsurance.module.claim;

import com.flightdelayinsurance.common.Page;
import com.flightdelayinsurance.module.system.Actor;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class ClaimListTest {
    private final JdbcTemplate db=mock(JdbcTemplate.class);
    private final ClaimController controller=new ClaimController(db,null,null,null);
    private final Page page=new Page(1,12);
    private final Actor admin=new Actor("1",Actor.ADMIN,null,null);

    @org.junit.jupiter.api.BeforeEach void count() {
        when(db.queryForObject(anyString(),eq(Long.class),any(Object[].class))).thenReturn(0L);
    }
    @Test void adminCountUsesOnlyClaimFilters() {
        controller.list(admin,page,"17","PAID",false);
        verify(db).queryForObject(contains("FROM insurance_claim c  WHERE 1=1 AND c.policy_id=? AND c.status=?"),
                eq(Long.class),eq(17L),eq("PAID"));
        verify(db).queryForList(contains("JOIN insurance_policy"),eq(17L),eq("PAID"),eq(12),eq(0L));
    }
    @Test void passengerScopeAndEventFilterRemainInCounts() {
        var rider=new Actor("2",Actor.PASSENGER,"8","9");
        controller.list(rider,page,null,null,false);
        verify(db).queryForObject(contains("WHERE p.passenger_id=?"),eq(Long.class),eq(8L));
        controller.list(admin,page,null,null,true);
        assertTrue(mockingDetails(db).getInvocations().stream().anyMatch(call -> {
            String sql=call.getArgument(0);
            return sql.startsWith("SELECT COUNT") && sql.contains("JOIN insurance_policy") && sql.contains("HAVING COUNT(*)>1") && sql.contains("v.latest>old_event.version");
        }));
    }
}
