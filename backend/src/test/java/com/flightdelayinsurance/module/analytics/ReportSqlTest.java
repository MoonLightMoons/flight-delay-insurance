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
    @Test void productDailyOnlyWhenEnabled() {
        var report=new ReportSql(args("currency","CNY","groupBy","PRODUCT"));
        assertTrue(report.plan(CASH,true,true).sql().contains("FROM v_analytics_settlement_product_daily "));
        assertTrue(report.plan(CASH,false,false).sql().contains("FROM v_analytics_settlement_product "));
        for (String group : List.of("DAY","MONTH")) {
            var plan=new ReportSql(args("currency","CNY","groupBy",group));
            assertTrue(plan.plan(CASH,true,true).sql().contains("FROM v_analytics_settlement_product_daily "));
            assertTrue(plan.plan(CASH,false,true).sql().contains("FROM v_analytics_settlement_daily "));
        }
        assertFalse(new ReportSql(args("flightNumber","1234")).plan(SEARCH).sql().contains("STRAIGHT_JOIN"));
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
    @Test void coverTwoYearsAndKeepAgentBounded() {
        var daily=new ReportSql(args("dateFrom","2024-01-01","dateTo","2026-01-01","groupBy","DAY"));
        assertEquals(731,daily.plan(ON_TIME,true,true).limit());
        assertEquals(100,daily.plan(ON_TIME,true,false).limit());
        var all=new ReportSql(args("dateFrom","2024-01-01","dateTo","2026-01-01"));
        assertEquals(20,all.plan(SEARCH).limit());
        for (String tool:List.of(ON_TIME,CAUSES,WEATHER,DELAY)) {
            Plan p=all.plan(tool,true,true);
            assertTrue(p.sql().contains("v_analytics_rollup"));
            assertEquals(p.params().size(),p.sql().chars().filter(c->c=='?').count());
        }
        var mixed=new ReportSql(args("dateFrom","2024-01-03","dateTo","2024-03-07")).plan(DELAY,true,true);
        assertEquals(List.of("2024-02-01","2024-03-01","2024-01-03","2024-02-01","2024-03-01","2024-03-07"),
                mixed.params().stream().limit(6).map(Object::toString).toList());
        var weather=new ReportSql(args("weatherThresholdMinutes","60")).plan(WEATHER,true,true);
        assertTrue(weather.sql().contains("v_analytics_weather"));
        assertEquals(weather.params().size(),weather.sql().chars().filter(c->c=='?').count());
        assertThrows(BusinessException.class,()->new ReportSql(args("weatherThresholdMinutes","1500")).plan(WEATHER,true,true));
    }
    @Test void rejectUnsafeOrUnboundedRequests() {
        for (var q:List.of(args("sql","SELECT 1"),args("limit","101"),args("groupBy","DAY;SELECT 1"),
                args("carrierId","1'"),args("dateTo","2027-05-01"),args("dateTo","2024-12-01")))
            assertThrows(BusinessException.class,()->new ReportSql(q).plan(ON_TIME));
        assertThrows(BusinessException.class,()->new ReportSql(args()).plan("raw_query"));
        assertThrows(BusinessException.class,()->new ReportSql(args("dateTo","2027-01-03")).plan(SEARCH));
        assertThrows(BusinessException.class,()->new ReportSql(args()).plan(RISK));
    }
}
