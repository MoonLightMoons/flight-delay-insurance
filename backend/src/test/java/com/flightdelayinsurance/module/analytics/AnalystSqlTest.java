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
        assertTrue(plan.sql().contains("ORDER BY `n` desc"));
        for (String invalid:List.of(BASE+";",BASE+" LIMIT 101",BASE+" GROUP BY other",
                BASE.replace("total","unknown"),BASE.replace("v_analytics_rollup","insurance_claim"),
                BASE.replace("2025-12-01","2027-01-02"),BASE+" ORDER BY missing"))
            assertThrows(BusinessException.class,()->parse(invalid));
    }

    @Test void compositeQueriesRetainGrainAndScope() {
        String sql = """
                WITH daily AS (SELECT flight_date, SUM(total) AS n FROM v_analytics_rollup
                  GROUP BY flight_date HAVING SUM(total)>1)
                SELECT a.flight_date, RANK() OVER (ORDER BY a.n DESC) AS position
                FROM daily a LEFT JOIN (SELECT settled_on, SUM(premium_amount) AS premium
                   FROM v_analytics_settlement_product_daily GROUP BY settled_on) b
                ON a.flight_date=b.settled_on WHERE a.n>(SELECT AVG(n) FROM daily)
                """;
        var plan=parse(sql).plan();
        assertTrue(plan.sql().contains("grain='C'"));
        assertTrue(plan.sql().contains("currency='CNY'"));
        assertTrue(plan.sql().contains(" OVER ("));
        for (String original:List.of("v_analytics_rollup","v_analytics_settlement_product_daily"))
            assertThrows(BusinessException.class,()->parse(sql.replace(original,"insurance_policy")));
        assertThrows(BusinessException.class,()->parse("WITH r AS (SELECT total FROM v_analytics_rollup) SELECT total FROM passenger"));
        assertThrows(BusinessException.class,()->parse(BASE.replace("SUM","unsupported")));
    }
    @Test void amountsNeedEvidence() {
        var refs=AgentTools.JSON.createArrayNode();
        refs.addObject().put("body","满足约定后赔200元");
        List<Map<String,Object>> reports=List.of(Map.of("dataSource","SIMULATED",
                "rows",List.of(Map.of("total_premium",133560,"premium_count",6678))));
        assertTrue(AgentFacts.amountsSupported("赔200元，本月总保费133,560元",reports,refs));
        assertFalse(AgentFacts.amountsSupported("保费6678元",reports,refs));
        assertFalse(AgentFacts.amountsSupported("保费133560元",List.of(),refs));
    }

    @Test void airportCodesUseAuthorizedDailyProjection() {
        var plan=parse("SELECT SUM(total) AS n FROM v_analytics_rollup_routes WHERE origin_code='ATL' AND destination_code='MIA'").plan();
        assertTrue(plan.sql().contains("FROM v_analytics_rollup WHERE grain='D'"));
        assertEquals(List.of("ATL","MIA",101),plan.params());
    }
}
