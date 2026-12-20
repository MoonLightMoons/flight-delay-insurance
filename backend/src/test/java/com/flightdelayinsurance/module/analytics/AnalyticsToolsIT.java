package com.flightdelayinsurance.module.analytics;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实分析从库冒烟：六个只读模板都要能在你们 1400 万行的库上跑通。
 * 默认跳过，配置 ANALYTICS_DB_URL / ANALYTICS_DB_USERNAME / ANALYTICS_DB_PASSWORD 后执行：
 * mvnw -Dtest=AnalyticsToolsIT test
 */
@EnabledIfEnvironmentVariable(named = "ANALYTICS_DB_URL", matches = ".+")
class AnalyticsToolsIT {
    @Test
    void allReadOnlyTemplatesRunAgainstReplica() {
        ReplicaReader reader = new ReplicaReader(System.getenv("ANALYTICS_DB_URL"),
                System.getenv().getOrDefault("ANALYTICS_DB_USERNAME", ""),
                System.getenv().getOrDefault("ANALYTICS_DB_PASSWORD", ""));
        try {
            AnalyticsQueries queries = new AnalyticsQueries(reader);
            LocalDate to = LocalDate.now().minusDays(2);
            LocalDate from = to.minusDays(6);
            Map<String, String> base = Map.of("dateFrom", from.toString(), "dateTo", to.toString());
            for (String tool : List.of(ReportSql.SEARCH, ReportSql.ON_TIME, ReportSql.DELAY, ReportSql.CAUSES,
                    ReportSql.WEATHER, ReportSql.CASH)) {
                Map<String, String> parameters = new HashMap<>(base);
                if (ReportSql.SEARCH.equals(tool)) parameters.put("limit", "5");
                // 结算模板要求币种必填且只接受 CNY，工具契约与后端校验保持一致。
                if (ReportSql.CASH.equals(tool)) parameters.put("currency", "CNY");
                Map<String, Object> data = queries.execute(tool, parameters);
                assertNotNull(data.get("columns"), tool + " 缺少列定义");
                assertTrue(((Number) data.get("rowCount")).intValue() >= 0);
                System.out.println(tool + " -> " + data.get("rowCount") + " 行，水位 " + data.get("dataAsOf")
                        + "，告警 " + data.get("warnings"));
            }
        } finally {
            reader.shutdown();
        }
    }
}
