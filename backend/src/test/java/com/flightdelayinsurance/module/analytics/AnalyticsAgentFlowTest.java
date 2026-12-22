package com.flightdelayinsurance.module.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 自然语言入口的闭环回归：真实 HTTP 往返 + 工具调用 + 服务端统计事实与图表生成。 */
class AnalyticsAgentFlowTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String GOOD_ANSWER = """
            {"status":"SUCCESS","answer":"2025-01-01 至 2025-02-01 共返回 1 行，AA 准点率 81.3%",
             "clarification":null,"chartType":"BAR","categoryKey":"carrierCode","valueKey":"onTimeRate"}
            """;
    private HttpServer server;
    private final AtomicInteger chats = new AtomicInteger();
    private final List<JsonNode> requests = new ArrayList<>();
    private volatile String finalAnswer = GOOD_ANSWER;
    private volatile String stubTool = ReportSql.ON_TIME;
    private volatile String stubArguments = "{\"dateFrom\":\"2025-01-01\",\"dateTo\":\"2025-02-01\",\"limit\":10}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
            synchronized (requests) {
                requests.add(body);
            }
            boolean first = chats.incrementAndGet() == 1;
            ObjectNode message = JSON.createObjectNode();
            message.put("role", "assistant");
            if (first) {
                message.putNull("content");
                ObjectNode call = message.putArray("tool_calls").addObject();
                call.put("id", "call-1");
                call.put("type", "function");
                ObjectNode function = call.putObject("function");
                function.put("name", stubTool);
                function.put("arguments", stubArguments);
            } else {
                message.put("content", finalAnswer);
            }
            ObjectNode reply = JSON.createObjectNode();
            reply.put("model", "stub-agent");
            ObjectNode choice = reply.putArray("choices").addObject();
            choice.put("index", 0);
            choice.set("message", message);
            byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void passesAllTwentyFourMonthlyRowsBackToModel() throws Exception {
        var queries = mock(AnalyticsQueries.class);
        when(queries.configured()).thenReturn(true);
        var data = new java.util.LinkedHashMap<>(onTimeData());
        var rows = java.util.stream.IntStream.range(0, 24).mapToObj(i ->
                java.util.Map.of("period", java.time.YearMonth.of(2024, 1).plusMonths(i).toString(),
                        "onTimeRate", 0.81)).toList();
        data.put("rows", rows);
        data.put("rowCount", 24);
        when(queries.execute(eq(ReportSql.ON_TIME), anyMap())).thenReturn(data);
        service(queries).ask("按月统计准点率", "AUTO");
        var feedback = JSON.readTree(requests.get(1).path("messages").path(3).path("content").asText());
        assertEquals(24, feedback.path("rows").size());
        assertEquals("2025-12", feedback.path("rows").path(23).path("period").asText());
    }

    @Test
    void chartsExactAmountTextWithoutChangingOriginalRows() {
        var rows = java.util.List.of(java.util.Map.<String,Object>of("productCode", "STD", "maxPayoutAmount", "6800.00"));
        var chart = AgentChart.build(AnalystSql.MONEY, rows, AnalyticsQueries.columns(rows), "BAR", null, null);
        assertEquals("BAR", chart.path("type").asText());
        assertEquals("CNY", chart.path("unit").asText());
        assertEquals(6800, chart.path("series").path(0).path("value").asInt());
        assertEquals("6800.00", rows.getFirst().get("maxPayoutAmount"));
    }

    @Test
    void nonAdminCannotDispatchSqlEvenWhenModelRequestsIt() {
        var queries = mock(AnalyticsQueries.class);
        when(queries.configured()).thenReturn(true);
        stubTool = AnalystSql.NAME;
        stubArguments = JSON.createObjectNode().put("sql", "SELECT product_code, MAX(payout_amount) FROM v_analytics_settlement_product_daily "
            + "WHERE settled_on >= '2025-12-01' AND settled_on < '2026-01-01' GROUP BY product_code").toString();
        service(queries).ask("产品日赔款峰值", "AUTO", false);
        org.mockito.Mockito.verify(queries, org.mockito.Mockito.never()).analyst(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void bindsDatesAndRestrictsSqlGrammar() {
        String sql = "SELECT product_code, MAX(payout_amount) FROM v_analytics_settlement_product_daily "
                + "WHERE settled_on >= '2025-12-01' AND settled_on < '2026-01-01' GROUP BY product_code";
        var query = AnalystSql.parse(JSON.createObjectNode().put("sql", sql));
        assertEquals("MAX", query.parameters().get("aggregate"));
        assertEquals("2025-12-01", query.plan().params().getFirst());
        assertTrue(query.plan().sql().contains("settled_on>=?"));
        for (var invalid : java.util.List.of(sql + ";", sql.replace("2025-12", "2025-13"),
                sql.replace("product_code", "other"), sql.replace("MAX", "COUNT")))
            assertThrows(BusinessException.class, () -> AnalystSql.parse(JSON.createObjectNode().put("sql", invalid)));
    }

    @Test
    void runsToolCallAndReturnsModelAnalysisBesideServerFacts() {
        AnalyticsQueries queries = mock(AnalyticsQueries.class);
        when(queries.configured()).thenReturn(true);
        when(queries.execute(eq(ReportSql.ON_TIME), anyMap())).thenReturn(onTimeData());

        ObjectNode reply = service(queries).ask("2025 年 1 月各航司准点率", "AUTO");

        assertEquals("SUCCESS", reply.path("status").asText());
        // 模型分析原样返回，统计数值另由服务端事实给出，两者互不覆盖。
        assertTrue(reply.path("answer").asText().contains("AA 准点率 81.3%"));
        assertEquals(1, reply.path("facts").size());
        assertTrue(reply.path("facts").path(0).asText().contains("准点率 81.3%"));
        assertTrue(reply.path("warnings").toString().equals("[]"));
        assertEquals("stub-agent", reply.path("model").asText());
        assertEquals(1, reply.path("toolCalls").size());
        assertEquals(ReportSql.ON_TIME, reply.path("toolCalls").path(0).path("tool").asText());
        assertEquals("BAR", reply.path("chart").path("type").asText());
        assertEquals("carrierCode", reply.path("chart").path("categoryKey").asText());
        assertEquals(1, reply.path("chart").path("series").size());
        assertEquals(2, chats.get());
        assertEquals(6, requests.get(0).path("tools").size());
        assertEquals("assistant", requests.get(1).path("messages").path(2).path("role").asText());
        assertEquals("tool", requests.get(1).path("messages").path(3).path("role").asText());
    }

    @Test
    void modelAnalysisIsKeptWhileFactsStayAuthoritative() {
        AnalyticsQueries queries = mock(AnalyticsQueries.class);
        when(queries.configured()).thenReturn(true);
        when(queries.execute(eq(ReportSql.ON_TIME), anyMap())).thenReturn(onTimeData());
        finalAnswer = "{\"status\":\"SUCCESS\",\"answer\":\"AA 准点率为 95.5%\",\"direction\":\"none\"}";

        ObjectNode reply = service(queries).ask("2025 年 1 月各航司准点率", "AUTO");

        assertEquals("SUCCESS", reply.path("status").asText());
        // 简化后不再用正则改写模型文本，数据库统计结果始终独立呈现。
        assertEquals("AA 准点率为 95.5%", reply.path("answer").asText());
        assertTrue(reply.path("facts").path(0).asText().contains("准点率 81.3%"));
    }

    @Test
    void emptyModelAnalysisKeepsFactsAndWarns() {
        AnalyticsQueries queries = mock(AnalyticsQueries.class);
        when(queries.configured()).thenReturn(true);
        when(queries.execute(eq(ReportSql.ON_TIME), anyMap())).thenReturn(onTimeData());
        finalAnswer = "{\"status\":\"SUCCESS\",\"answer\":\"\"}";

        ObjectNode reply = service(queries).ask("2025 年 1 月各航司准点率", "AUTO");

        assertEquals("", reply.path("answer").asText());
        assertEquals(1, reply.path("facts").size());
        assertTrue(reply.path("warnings").toString().contains("模型未给出分析"));
    }

    @Test
    void rejectsUnconfiguredModelBeforeCallingUpstream() {
        AnalyticsQueries queries = mock(AnalyticsQueries.class);
        when(queries.configured()).thenReturn(true);
        AnalyticsAgentService disabled = new AnalyticsAgentService(queries, JSON, AgentSettings.disabled());

        assertFalse(disabled.configured());
        assertThrows(BusinessException.class, () -> disabled.ask("2025 年准点率", "AUTO"));
        assertEquals(0, chats.get());
    }

    @Test
    void failedToolNeverLeaksModelStatistics() {
        stubTool = ReportSql.CASH;
        stubArguments = "{\"dateFrom\":\"2025-01-01\",\"dateTo\":\"2025-02-01\"}";
        AnalyticsQueries queries = mock(AnalyticsQueries.class);
        when(queries.configured()).thenReturn(true);
        when(queries.execute(eq(ReportSql.CASH), anyMap()))
                .thenThrow(new BusinessException(HttpStatus.BAD_REQUEST, "仅支持 CNY"));
        finalAnswer = "{\"status\":\"SUCCESS\",\"answer\":\"赔付比 45.6%，涉及 1234 笔\"}";

        ObjectNode reply = service(queries).ask("结算赔付比", "AUTO");

        assertEquals("NEED_CLARIFICATION", reply.path("status").asText());
        assertFalse(reply.path("answer").asText().contains("45.6"));
        assertFalse(reply.path("answer").asText().contains("1234"));
        assertEquals(0, reply.path("facts").size());
        assertEquals("AMBIGUOUS", reply.path("toolCalls").path(0).path("errorType").asText());
        // 模型可以再试一次，但失败后仍不得把它的数字带进回答。
        assertEquals(2, chats.get());
    }

    @Test
    void emptyResultExplainsWithoutAnyNumbers() {
        AnalyticsQueries queries = mock(AnalyticsQueries.class);
        when(queries.configured()).thenReturn(true);
        when(queries.execute(eq(ReportSql.ON_TIME), anyMap())).thenReturn(emptyData());
        finalAnswer = "{\"status\":\"SUCCESS\",\"answer\":\"AA 准点率 0%\"}";

        ObjectNode reply = service(queries).ask("2025 年 1 月各航司准点率", "AUTO");

        assertEquals("NEED_CLARIFICATION", reply.path("status").asText());
        assertTrue(reply.path("answer").asText().contains("没有匹配"));
        assertFalse(reply.path("answer").asText().matches(".*\\d.*"));
        assertEquals(0, reply.path("rowCount").asInt());
    }

    @Test
    void allToolFailuresSurfaceAsUnavailable() {
        AnalyticsQueries queries = mock(AnalyticsQueries.class);
        when(queries.configured()).thenReturn(true);
        when(queries.execute(eq(ReportSql.ON_TIME), anyMap()))
                .thenThrow(new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "从库不可用"));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service(queries).ask("2025 年 1 月各航司准点率", "AUTO"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        assertEquals(2, chats.get());
    }

    private AnalyticsAgentService service(AnalyticsQueries queries) {
        AgentSettings settings = new AgentSettings("http://127.0.0.1:" + server.getAddress().getPort(), null,
                "stub-agent", 8000, 3, 0, java.util.Set.of(com.flightdelayinsurance.module.system.Actor.ADMIN));
        return new AnalyticsAgentService(queries, JSON, settings);
    }

    private static Map<String, Object> emptyData() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", ReportSql.ON_TIME);
        data.put("parameters", Map.of("dateFrom", "2025-01-01", "dateTo", "2025-02-01"));
        data.put("dataAsOf", "2026-12-19T16:30:00Z");
        data.put("rowCount", 0);
        data.put("truncated", false);
        data.put("rows", List.of());
        data.put("warnings", List.of("该范围没有匹配记录"));
        data.put("columns", List.of());
        return data;
    }

    private static Map<String, Object> onTimeData() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("carrierId", "1");
        row.put("carrierCode", "AA");
        row.put("totalFlights", 16);
        row.put("eligibleFlights", 16);
        row.put("onTimeRate", 0.8125);
        row.put("delayRate", 0.1875);
        row.put("lowSample", false);
        List<Map<String, Object>> rows = List.of(row);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("queryId", "q-1");
        data.put("tool", ReportSql.ON_TIME);
        data.put("parameters", Map.of("dateFrom", "2025-01-01", "dateTo", "2025-02-01", "limit", "10"));
        data.put("dataSource", "BTS");
        data.put("metricVersion", "v1");
        data.put("dataAsOf", "2026-12-19T16:30:00Z");
        data.put("rowCount", rows.size());
        data.put("truncated", false);
        data.put("rows", rows);
        data.put("warnings", List.of());
        data.put("columns", List.of(Map.of("key", "carrierCode", "label", "航司", "type", "string", "unit", ""),
                Map.of("key", "onTimeRate", "label", "准点率", "type", "number", "unit", "比例")));
        return data;
    }
}
