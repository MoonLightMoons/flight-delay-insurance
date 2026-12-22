package com.flightdelayinsurance.module.analytics;

import com.flightdelayinsurance.common.exception.BusinessException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AnalystSqlTest {
    private static final String BASE = "SELECT SUM(total) FROM v_analytics_rollup WHERE flight_date >= '2025-12-01' AND flight_date < '2026-01-01'";
    private AnalystSql parse(String sql) {
        return AnalystSql.parse(AgentTools.JSON.createObjectNode().put("sql",sql));
    }

    @Test void catalogAndPlan() {
        assertEquals(3,parse("SHOW TABLES").metadata().size());
        assertNull(parse("DESCRIBE v_analytics_rollup").plan());
        assertNull(parse("SHOW INDEX FROM v_analytics_rollup").plan());
        assertTrue(parse("EXPLAIN "+BASE).plan().sql().startsWith("EXPLAIN SELECT"));
        assertThrows(BusinessException.class,()->parse("DESCRIBE insurance_policy"));
    }

    @Test void bindsAndGroups() {
        var plan=parse(BASE.replace("SUM(total)","bts_carrier_code, SUM(total) AS n, SUM(cancelled)")
                +" AND bts_carrier_code='AA' GROUP BY bts_carrier_code ORDER BY n DESC LIMIT 3").plan();
        assertEquals(List.of("2025-12-01","2026-01-01","AA",4),plan.params());
        assertTrue(plan.sql().contains("ORDER BY sum_total DESC"));
        for (String invalid:List.of(BASE+";",BASE+" LIMIT 101",BASE+" GROUP BY flight_date",
                BASE.replace("total","unknown"),BASE.replace("v_analytics_rollup","insurance_claim"),
                BASE.replace("2025-12-01","2026-01-02"),BASE+" ORDER BY missing"))
            assertThrows(BusinessException.class,()->parse(invalid));
    }

    @Test void preciseQuestionsKeepScope() {
        assertNull(ExactReport.match("2025年12月AA航班总数是多少？"));
        assertNull(ExactReport.match("2025年12月延误率恰好100%的航线一共有多少条？有效样本至少30班。"));
        assertTrue(ExactReport.match("2024年航班总数").answer(Map.of("flightCount",327)).contains("327 班"));
        var route=ExactReport.match("2025年12月延误率恰好100%的航线一共有多少条？有效样本至少1班。");
        assertTrue(route.query().plan().sql().contains("= SUM(eligible)"));
        assertTrue(ExactReport.match("2025年12月有没有延误率超过100%的航线？").query().plan().sql().contains("> SUM(eligible)"));
        assertTrue(ExactReport.match("2025年12月三个产品合计的保费和赔付比是多少？")
                .answer(Map.of("sumPremiumAmount","3","sumPayoutAmount","2")).contains("66.67%"));
    }
}
