package com.flightdelayinsurance.module.analytics;

import com.flightdelayinsurance.common.exception.BusinessException;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.flightdelayinsurance.module.analytics.ReportSql.*;

class ReportSqlTest {
    Map<String,String> args(String... pairs) {
        var q=new HashMap<>(Map.of("dateFrom","2025-01-01","dateTo","2025-02-01"));
        for(int i=0;i<pairs.length;i+=2) q.put(pairs[i],pairs[i+1]);
        return q;
    }
    @Test void onlyFixedBoundedTemplates() {
        for (var tool:List.of(ON_TIME,WEATHER,DELAY,SEARCH,CAUSES,CASH,RISK)) {
            var params=tool.equals(CASH)?args("currency","CNY"):args("originAirportId","12","destinationAirportId","16");
            var p=new ReportSql(params).plan(tool);
            assertTrue(p.sql().strip().startsWith("SELECT "));
            assertFalse(p.sql().contains(";"));
            assertFalse(p.sql().contains("2025-01-01"));
            assertEquals(p.params().size(),p.sql().chars().filter(c->c=='?').count());
            assertTrue(p.limit()<=100);
        }
    }
    @Test void rejectUnsafeOrUnboundedRequests() {
        for (var q:List.of(args("sql","SELECT 1"),args("limit","101"),args("groupBy","DAY;SELECT 1"),
                args("carrierId","1'"),args("dateTo","2027-05-01"),args("dateTo","2024-12-01")))
            assertThrows(BusinessException.class,()->new ReportSql(q).plan(ON_TIME));
        assertThrows(BusinessException.class,()->new ReportSql(args()).plan("raw_query"));
        assertThrows(BusinessException.class,()->new ReportSql(args("dateTo","2025-02-02")).plan(SEARCH));
        assertThrows(BusinessException.class,()->new ReportSql(args()).plan(RISK));
    }
}
