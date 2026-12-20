package com.flightdelayinsurance.module.analytics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.system.Actor;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 精算 Agent 的工具白名单、参数收敛、图表生成、数值核验与确定性摘要回归。 */
class AnalyticsAgentTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void schemasExposeSixWhitelistedTools() {
        assertEquals(6, AgentTools.ALL.size());
        assertEquals(ReportSql.SEARCH, AgentTools.ALL.getFirst().name());
        ObjectNode wire = AgentTools.ALL.getFirst().wire();
        assertEquals("function", wire.path("type").asText());
        assertEquals(ReportSql.SEARCH, wire.path("function").path("name").asText());
        assertEquals("object", wire.path("function").path("parameters").path("type").asText());
        assertFalse(wire.path("function").path("parameters").path("additionalProperties").asBoolean(true));
        assertEquals("dateFrom", wire.path("function").path("parameters").path("required").path(0).asText());
    }

    @Test
    void normalizeConvertsIntegersAndRejectsOtherTypes() throws Exception {
        Map<String, String> parameters = AgentTools.normalize(ReportSql.ON_TIME,
                JSON.readTree("{\"dateFrom\":\"2025-01-01\",\"dateTo\":\"2025-02-01\",\"limit\":20}"));
        assertEquals("20", parameters.get("limit"));
        assertEquals("2025-01-01", parameters.get("dateFrom"));
        assertThrows(BusinessException.class,
                () -> AgentTools.normalize(ReportSql.ON_TIME, JSON.readTree("{\"limit\":true}")));
        assertThrows(BusinessException.class,
                () -> AgentTools.normalize("drop_table", JSON.readTree("{}")));
        assertThrows(BusinessException.class,
                () -> AgentTools.normalize(ReportSql.ON_TIME, JSON.readTree("[]")));
    }

    @Test
    void planRejectsUnknownParametersAndLongWindows() {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("dateFrom", "2024-01-01");
        parameters.put("dateTo", "2025-12-01");
        parameters.put("limit", "10");
        assertThrows(BusinessException.class, () -> new ReportSql(parameters).plan(ReportSql.ON_TIME));
        parameters.put("dateTo", "2024-06-01");
        parameters.put("sql", "SELECT 1");
        assertThrows(BusinessException.class, () -> new ReportSql(parameters).plan(ReportSql.ON_TIME));
        parameters.remove("sql");
        parameters.put("minSampleCount", "30");
        assertThrows(BusinessException.class, () -> new ReportSql(parameters).plan(ReportSql.ON_TIME));
    }

    @Test
    void chartUsesServerRowsAndFallsBackToTable() {
        List<Map<String, Object>> rows = List.of(
                row("carrierCode", "AA", "onTimeRate", 0.8125),
                row("carrierCode", "UA", "onTimeRate", 0.75));
        List<Map<String, String>> columns = List.of(column("onTimeRate", "准点率", "比例"));
        ObjectNode chart = AgentChart.build(ReportSql.ON_TIME, rows, columns, "AUTO", null, null);
        assertEquals("BAR", chart.path("type").asText());
        assertEquals("carrierCode", chart.path("categoryKey").asText());
        assertEquals("onTimeRate", chart.path("valueKey").asText());
        assertEquals("ratio", chart.path("unit").asText());
        assertEquals(2, chart.path("series").size());
        assertEquals("AA", chart.path("series").path(0).path("label").asText());

        ObjectNode table = AgentChart.build(ReportSql.SEARCH, rows, columns, "PIE", null, null);
        assertEquals("TABLE", table.path("type").asText());
    }

    @Test
    void chartRejectsPieOverEightSlices() {
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 9; i++) rows.add(row("causeType", "T" + i, "causeMinutes", 10 + i));
        ObjectNode chart = AgentChart.build(ReportSql.CAUSES, rows, List.of(), "PIE", null, null);
        assertEquals("BAR", chart.path("type").asText());
    }

    @Test
    void answerGuardAcceptsOnlyNumbersFromResults() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", ReportSql.ON_TIME);
        data.put("rowCount", 2);
        data.put("parameters", Map.of("dateFrom", "2025-01-01", "dateTo", "2025-02-01"));
        data.put("rows", List.of(row("carrierCode", "AA", "onTimeRate", 0.8125)));
        List<Map<String, Object>> results = List.of(data);
        assertTrue(AnalyticsAgentService.grounded("2025-01-01 至 2025-02-01 共 2 行，AA 准点率 81.3%", results));
        assertFalse(AnalyticsAgentService.grounded("AA 准点率为 95.5%", results));
        assertFalse(AnalyticsAgentService.grounded("", results));
    }

    @Test
    void metricsMustMatchDeclaredIndicator() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("carrierCode", "AA");
        row.put("totalFlights", 100);
        row.put("onTimeRate", 0.8);
        row.put("delayRate", 0.2);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", ReportSql.ON_TIME);
        data.put("rowCount", 1);
        data.put("parameters", Map.of("dateFrom", "2025-01-01", "dateTo", "2025-02-01"));
        data.put("rows", List.of(row));
        List<Map<String, Object>> results = List.of(data);

        assertTrue(AnalyticsAgentService.grounded("AA 准点率 80%，延误率 20%", results));
        assertTrue(AnalyticsAgentService.grounded("AA 准点率为 80%，到达延误率为 20%", results));
        // 两个比例数字都在允许集合内，指标互换只能被指标级核验拦下。
        assertFalse(AnalyticsAgentService.grounded("AA 准点率 20%，延误率 80%", results));
        assertFalse(AnalyticsAgentService.grounded("AA 到达延误率 80%", results));
        assertFalse(AnalyticsAgentService.grounded("AA 准点率 81%", results));
    }

    @Test
    void percentageUnitMistakeIsRejected() {
        List<Map<String, Object>> results = onTimeData();
        assertTrue(AnalyticsAgentService.grounded("AA 准点率 80%", results));
        assertTrue(AnalyticsAgentService.grounded("AA 准点率 80.0%", results));
        // 实际 80%，写成 0.8% 属于单位错误，不能再靠原始比例写法蒙过去。
        assertFalse(AnalyticsAgentService.grounded("AA 准点率 0.8%", results));
        assertFalse(AnalyticsAgentService.grounded("AA 延误率 0.2%", results));
    }

    @Test
    void crossCarrierValueSwapIsRejected() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", ReportSql.ON_TIME);
        data.put("parameters", Map.of("dateFrom", "2025-01-01", "dateTo", "2025-02-01"));
        data.put("rows", List.of(carrierRow("AA", 0.8125, 0.1875, 16),
                carrierRow("UA", 0.75, 0.25, 20)));
        List<Map<String, Object>> results = List.of(data);
        assertTrue(AnalyticsAgentService.grounded("AA 准点率 81.3%，UA 准点率 75%", results));
        assertFalse(AnalyticsAgentService.grounded("AA 准点率 75%，UA 准点率 81.3%", results));
        // 句子里只有一个分组时，另一个分组的数值也不能借用。
        assertFalse(AnalyticsAgentService.grounded("AA 准点率 75%", results));
    }

    @Test
    void narrativeKeepsOnlyQualitativeText() {
        AgentFacts.Narrative mixed = AgentFacts.qualitative("AA 的整体准点表现较好，准点率 81.3%。延误主要由天气导致。");
        assertTrue(mixed.dropped());
        assertFalse(mixed.text().contains("81.3"));
        assertTrue(mixed.text().contains("AA 的整体准点表现较好"));
        assertTrue(mixed.text().contains("延误主要由天气导致"));
        AgentFacts.Narrative clean = AgentFacts.qualitative("AA 的整体准点表现优于 UA。");
        assertFalse(clean.dropped());
        assertEquals("AA 的整体准点表现优于 UA。", clean.text());
    }

    @Test
    void serverFactsCoverCountsAmountsAndMinutes() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("route", "PEK→SHA");
        row.put("totalFlights", 1234);
        row.put("averageArrivalDelayMinutes", 18.75);
        row.put("premiumAmount", "1234567.5");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", ReportSql.ON_TIME);
        data.put("parameters", Map.of("dateFrom", "2025-01-01", "dateTo", "2025-02-01"));
        data.put("rows", List.of(row));
        data.put("columns", List.of(column("totalFlights", "航班总数", "班"),
                column("averageArrivalDelayMinutes", "平均到达延误", "分钟"),
                column("premiumAmount", "保费金额", "元")));
        String fact = AgentFacts.conclusions(List.of(data), 5).getFirst();
        assertTrue(fact.contains("航班总数 1,234 班"));
        assertTrue(fact.contains("平均到达延误 18.8 分钟"));
        assertTrue(fact.contains("保费金额 1,234,567.50 元"));
    }

    @Test
    void answerBodyIsServerFactsPlusQualitativeAnalysis() {
        List<Map<String, Object>> results = onTimeData();
        String answer = AnalyticsAgentService.factsText("AA 的整体准点表现较好。", results);
        assertTrue(answer.contains("准点率 80%"));
        assertTrue(answer.contains("以上数值由服务端按固定模板计算"));
        assertTrue(answer.endsWith("AA 的整体准点表现较好。"));
        // 没有定性解释时只展示服务端事实，不拼接任何模型文本。
        assertEquals(AnalyticsAgentService.factsAnswer(results), AnalyticsAgentService.factsText("", results));
    }

    @Test
    void serverFactsCarryIndicatorNamesAndValues() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("route", "PEK→SHA");
        row.put("eligibleFlights", 1234);
        row.put("delayRate", 0.4213);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", ReportSql.DELAY);
        data.put("parameters", Map.of("dateFrom", "2025-01-01", "dateTo", "2025-02-01"));
        data.put("rows", List.of(row));
        data.put("columns", List.of(column("delayRate", "到达延误率", "比例"),
                column("eligibleFlights", "有效样本", "班")));
        List<String> facts = AgentFacts.conclusions(List.of(data), 5);
        assertEquals(1, facts.size());
        assertTrue(facts.getFirst().contains("2025-01-01 至 2025-02-01"));
        assertTrue(facts.getFirst().contains("PEK→SHA"));
        assertTrue(facts.getFirst().contains("到达延误率 42.1%"));
        assertTrue(facts.getFirst().contains("有效样本 1,234 班"));
        assertTrue(AnalyticsAgentService.grounded(facts.getFirst(), List.of(data)));
    }

    @Test
    void settlementToolRequiresCurrencyUpfront() throws Exception {
        ObjectNode cash = AgentTools.byName(ReportSql.CASH).wire();
        ArrayNode required = (ArrayNode) cash.path("function").path("parameters").path("required");
        assertTrue(required.toString().contains("currency"));

        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("dateFrom", "2025-01-01");
        parameters.put("dateTo", "2025-02-01");
        assertThrows(BusinessException.class, () -> new ReportSql(parameters).plan(ReportSql.CASH));
        parameters.put("currency", "CNY");
        assertNotNull(new ReportSql(parameters).plan(ReportSql.CASH));
    }

    @Test
    void summaryUsesDeterministicFields() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", ReportSql.DELAY);
        data.put("rowCount", 1);
        data.put("parameters", Map.of("dateFrom", "2025-01-01", "dateTo", "2025-02-01"));
        data.put("rows", List.of(row("route", "PEK→SHA", "delayRate", 0.4213)));
        String text = AnalyticsAgentService.summary(List.of(data));
        assertTrue(text.contains("2025-01-01"));
        assertTrue(text.contains("PEK→SHA"));
        assertTrue(text.contains("42.1%"));
    }

    @Test
    void replyParserAcceptsFencesAndPlainText() {        ObjectNode parsed = AnalyticsAgentService.parseReply(
                "```json\n{\"status\":\"NEED_CLARIFICATION\",\"answer\":\"请补充区间\"}\n```", JSON);
        assertEquals("NEED_CLARIFICATION", parsed.path("status").asText());
        ObjectNode plain = AnalyticsAgentService.parseReply("没有可用数据", JSON);
        assertEquals("SUCCESS", plain.path("status").asText());
        assertEquals("没有可用数据", plain.path("answer").asText());
    }

    @Test
    void groundedAcceptsThousandsSeparatorsAndFullWidthPercent() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", ReportSql.ON_TIME);
        data.put("rowCount", 1234);
        data.put("parameters", Map.of("dateFrom", "2025-01-01", "dateTo", "2025-02-01"));
        data.put("rows", List.of(row("carrierCode", "AA", "onTimeRate", 0.8125)));
        assertTrue(AnalyticsAgentService.grounded("共 1,234 班，AA 准点率 81.3％", List.of(data)));
        assertFalse(AnalyticsAgentService.grounded("共 1,234 班，AA 准点率 81.3％", List.of()));
    }

    @Test
    void cashAnswerAlwaysCarriesSimulatedNotice() {
        assertEquals("赔款 1 元（结算数据为模拟资金流水，并非 BTS 实测。）",
                AnalyticsAgentService.cashDisclosure("赔款 1 元", ReportSql.CASH));
        assertEquals("模拟资金流水：赔款 1 元",
                AnalyticsAgentService.cashDisclosure("模拟资金流水：赔款 1 元", ReportSql.CASH));
        assertEquals("准点率 81.3%", AnalyticsAgentService.cashDisclosure("准点率 81.3%", ReportSql.ON_TIME));
    }

    @Test
    void largeSeriesFallBackToTableWithoutSeries() {
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 31; i++) rows.add(row("carrierCode", "C" + i, "onTimeRate", 0.5));
        ObjectNode chart = AgentChart.build(ReportSql.ON_TIME, rows, List.of(), "BAR", null, null);
        assertEquals("TABLE", chart.path("type").asText());
        assertFalse(chart.has("series"));
    }

    @Test
    void settingsParseRolesAndRejectUnknownValues() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("analytics-agent.base", "http://127.0.0.1:18090");
        env.put("analytics-agent.model", "m");
        env.put("analytics-agent.max-tool-calls", "5");
        env.put("analytics-agent.roles", "admin, ops");
        AgentSettings settings = AgentSettings.from(env::get);
        assertEquals(5, settings.maxToolCalls());
        assertTrue(settings.roles().contains(Actor.ADMIN));
        assertTrue(settings.roles().contains(Actor.OPS));

        env.put("analytics-agent.roles", "root");
        assertThrows(BusinessException.class, () -> AgentSettings.from(env::get));
        env.put("analytics-agent.roles", "ADMIN");
        env.put("analytics-agent.max-tool-calls", "6");
        assertThrows(BusinessException.class, () -> AgentSettings.from(env::get));
    }

    private static List<Map<String, Object>> onTimeData() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", ReportSql.ON_TIME);
        data.put("rowCount", 1);
        data.put("parameters", Map.of("dateFrom", "2025-01-01", "dateTo", "2025-02-01"));
        data.put("rows", List.of(carrierRow("AA", 0.8, 0.2, 100)));
        data.put("columns", List.of(column("carrierCode", "航司", "string"),
                column("onTimeRate", "准点率", "比例"),
                column("delayRate", "到达延误率", "比例"),
                column("totalFlights", "航班总数", "班")));
        return List.of(data);
    }

    private static Map<String, Object> carrierRow(String code, double onTime, double delay, int flights) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("carrierCode", code);
        row.put("totalFlights", flights);
        row.put("eligibleFlights", flights);
        row.put("onTimeRate", onTime);
        row.put("delayRate", delay);
        return row;
    }

    private static Map<String, Object> row(String key, Object value, String metric, Object number) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put(key, value);
        row.put(metric, number);
        return row;
    }

    private static Map<String, String> column(String key, String label, String unit) {
        Map<String, String> column = new LinkedHashMap<>();
        column.put("key", key);
        column.put("label", label);
        column.put("unit", unit);
        return column;
    }
}
