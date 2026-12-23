package com.flightdelayinsurance.module.finance;

import com.flightdelayinsurance.common.Page;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.finance.CheckpointService.Target;
import com.flightdelayinsurance.module.system.Actor;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class CheckpointServiceTest {
    final JdbcTemplate db=mock(JdbcTemplate.class);
    final CheckpointService service=new CheckpointService(db);
    final FinanceController api=new FinanceController(db,new ReconciliationMetrics(),service);
    final LocalDateTime now=LocalDateTime.of(2026,12,23,12,0);
    final Target reserve=new Target(null,"1");

    @Test void requiresSingleAccountAndAdministrator() {
        assertThrows(BusinessException.class,()->new Target("1","2").key());
        assertThrows(BusinessException.class,()->new Target(null,null).key());
        for(String role:List.of(Actor.PASSENGER,Actor.OPS)) {
            Actor actor=new Actor("1",role,"1","1");
            assertThrows(BusinessException.class,()->api.capture(actor,reserve));
            assertThrows(BusinessException.class,()->api.history(actor,reserve,new Page(1,10)));
        }
        verifyNoInteractions(db);
    }

    @Test void savesObservedBalanceOnceAndSkipsUnchangedRestart() {
        when(db.queryForList(contains("FOR UPDATE"),eq(BigDecimal.class),eq(1L))).thenReturn(List.of(BigDecimal.TEN));
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class)).thenReturn(now);
        when(db.queryForObject(contains("MAX(as_of)"),eq(LocalDateTime.class),eq(1L)))
                .thenReturn(null,now.minusMinutes(1));
        assertEquals(now.toInstant(ZoneOffset.UTC),service.capture(reserve,true));
        assertEquals(now.minusMinutes(1).toInstant(ZoneOffset.UTC),service.capture(reserve,true));
        verify(db,times(1)).update(contains("INSERT INTO account_checkpoint"),eq(1L),eq(now),eq(BigDecimal.TEN));
    }

    @Test void liveBalanceIsIndependentOfLedgerAndMissingOpeningStaysUnknown() {
        when(db.queryForList(startsWith("SELECT balance_amount"),eq(BigDecimal.class),eq(1L)))
                .thenReturn(List.of(new BigDecimal("81.00")));
        when(db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class)).thenReturn(now);
        when(db.queryForMap(contains("fund_transaction"),any(Object[].class))).thenReturn(new HashMap<>(Map.of(
                "income",BigDecimal.ZERO,"expense",new BigDecimal("20.00"))));
        var actor=new Actor("1",Actor.ADMIN,null,null);
        var range=new FinanceController.Account(null,"1",now.minusHours(1).toInstant(ZoneOffset.UTC),
                now.plusHours(1).toInstant(ZoneOffset.UTC));
        var result=(Map<?,?>)api.reconcile(actor,range).data();
        assertEquals("LIVE",result.get("closingSource"));
        assertEquals("81.00",result.get("closing"));
        assertNull(result.get("difference"));
        doReturn(List.of(new FinanceController.Anchor(now.minusHours(1),new BigDecimal("100.00"))))
                .when(db).query(contains("FROM account_checkpoint"),any(org.springframework.jdbc.core.RowMapper.class),
                        eq(1L),eq(now.minusHours(1)));
        var checked=(Map<?,?>)api.reconcile(actor,range).data();
        assertEquals("80.00",checked.get("expected"));
        assertEquals("1.00",checked.get("difference"));
    }
}
