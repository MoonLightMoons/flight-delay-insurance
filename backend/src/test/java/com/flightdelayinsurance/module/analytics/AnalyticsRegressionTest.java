package com.flightdelayinsurance.module.analytics;

import com.flightdelayinsurance.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AnalyticsRegressionTest {
    @Test void snapshotDatesAndGrouping() {
        var p = new LinkedHashMap<String,String>();
        p.put("dateFrom","2024-02-29");
        p.put("dateTo","2024-03-01");
        p.put("groupBy","PRODUCT");
        assertEquals("2024-02-29",p.get("dateFrom"));
        p.put("currency","CNY");
        assertTrue(new ReportSql(p).plan(ReportSql.CASH).sql().contains("v_analytics_settlement_product"));
    }

    @Test void weatherMinutesAndRatesUseDifferentRankings() {
        var p = new LinkedHashMap<String,String>();
        p.putAll(Map.of("dateFrom","2025-01-01","dateTo","2025-02-01","rankBy","MINUTES"));
        for (boolean rollup : List.of(true,false)) {
            var plan = new ReportSql(p).plan(ReportSql.WEATHER,rollup,false);
            assertTrue(plan.sql().contains("weatherMinutes"));
            assertEquals(plan.params().size(),plan.sql().chars().filter(c -> c=='?').count());
        }
        p.put("rankBy","RATE");
        assertTrue(new ReportSql(p).plan(ReportSql.WEATHER).sql().contains("severeWeatherDelayRate"));
        p.put("rankBy","UNKNOWN");
        assertThrows(BusinessException.class,()->new ReportSql(p).plan(ReportSql.WEATHER));
    }

    @Test void dateAndProductCategoriesRender() {
        assertEquals("TABLE",AgentChart.requested("请画折线图","AUTO","TABLE"));
        var chart=AgentChart.build(ReportSql.ON_TIME,List.of(Map.of("period",java.sql.Date.valueOf("2025-12-31"),
                "onTimeRate",0.8)),List.of(),"LINE",null,null);
        assertEquals("2025-12-31",chart.at("/series/0/label").asText());
        assertEquals("productCode",AgentChart.category(ReportSql.CASH,List.of(Map.of("productCode","STD")),null));
    }
}
