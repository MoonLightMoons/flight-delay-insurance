package com.flightdelayinsurance.module.analytics;

import com.flightdelayinsurance.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AnalyticsRegressionTest {
    @Test void snapshotDatesAndGrouping() {
        var p = new LinkedHashMap<String,String>();
        AgentTools.applyIntent("哪些航线延误率最高？", ReportSql.DELAY, p);
        assertEquals(Map.of("dateFrom","2025-12-02","dateTo","2026-01-01"), p);
        p.put("dateFrom","2024-02-29");
        AgentTools.applyIntent("2024年2月29日按产品统计赔付比", ReportSql.CASH, p);
        assertEquals("2024-02-29",p.get("dateFrom"));
        p.put("currency","CNY");
        assertTrue(new ReportSql(p).plan(ReportSql.CASH).sql().contains("v_analytics_settlement_product"));
    }

    @Test void weatherMinutesAndRatesUseDifferentRankings() {
        var p = new LinkedHashMap<String,String>();
        AgentTools.applyIntent("天气延误分钟数最多的航线",ReportSql.WEATHER,p);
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
        assertEquals("LINE",AgentChart.requested("请画折线图","AUTO","TABLE"));
        var chart=AgentChart.build(ReportSql.ON_TIME,List.of(Map.of("period",java.sql.Date.valueOf("2025-12-31"),
                "onTimeRate",0.8)),List.of(),"LINE",null,null);
        assertEquals("2025-12-31",chart.at("/series/0/label").asText());
        assertEquals("productCode",AgentChart.category(ReportSql.CASH,List.of(Map.of("productCode","STD")),null));
    }
}
