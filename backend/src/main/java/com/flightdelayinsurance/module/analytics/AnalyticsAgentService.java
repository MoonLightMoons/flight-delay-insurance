package com.flightdelayinsurance.module.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.flightdelayinsurance.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * 精算分析的自然语言入口：模型在当前角色授权的工具内选择，参数经服务端收敛后交给固定 SQL 模板，
 * 统计数值与图表由服务端确定性生成，模型负责引用这些数据做解释，不再对自然语言做正则核验。
 */
@Service
@Profile("business")
public class AnalyticsAgentService {
    private static final Logger LOG = LoggerFactory.getLogger(AnalyticsAgentService.class);
    private static final Set<String> STATUS = Set.of("SUCCESS", "NEED_CLARIFICATION");
    /** 工具失败分类：参数不明确与查询服务异常需要给用户完全不同的处置建议。 */
    private static final String AMBIGUOUS = "AMBIGUOUS";
    private static final String SERVICE = "SERVICE";
    private static final String CLARIFY_HINT = "统计条件不完整或参数不被接受，请补充日期区间、统计对象与指标，"
            + "例如“2025 年各航司准点率”。";
    private static final String NO_DATA_HINT = "所选区间与筛选条件下没有匹配的历史航班记录，请调整日期区间或筛选条件。";
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private final AnalyticsQueries queries;
    private final ObjectMapper json;
    private final AgentSettings settings;
    private final Semaphore slots = new Semaphore(2);

    @Autowired
    public AnalyticsAgentService(AnalyticsQueries queries, ObjectMapper json, Environment environment) {
        this(queries, json, settings(environment));
    }

    AnalyticsAgentService(AnalyticsQueries queries, ObjectMapper json, AgentSettings settings) {
        this.queries = queries;
        this.json = json;
        this.settings = settings;
    }

    private static AgentSettings settings(Environment environment) {
        try {
            return AgentSettings.from(environment::getProperty);
        } catch (RuntimeException e) {
            LOG.warn("精算分析模型配置无效，自然语言入口停用：{}", e.getMessage());
            return AgentSettings.disabled();
        }
    }

    public boolean configured() {
        return settings.configured();
    }

    /** 按配置放行角色，默认仅保险公司管理员。 */
    public String[] allowed() {
        return settings.allowed();
    }

    ObjectNode ask(String question, String preference) {
        return ask(question, preference, false);
    }

    ObjectNode ask(String question, String preference, boolean admin) {
        return ask(question, preference, admin, List.of(), NO_EVENTS);
    }

    private static final java.util.function.Consumer<Object> NO_EVENTS = ignored -> {};

    public ObjectNode converse(String question, boolean admin, List<String> history,
            java.util.function.Consumer<Object> send) {
        return ask(question, "AUTO", admin, history, send);
    }

    private ObjectNode ask(String question, String preference, boolean admin, List<String> history,
            java.util.function.Consumer<Object> send) {
        if (!settings.configured())
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "精算分析模型未配置，仍可使用受控统计接口");
        if (!queries.configured())
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "分析从库未就绪，请稍后重试");
        if (!slots.tryAcquire())
            throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS, "分析助手正在处理其他问题");
        try {
            return run(question, preference, admin, history, send);
        } finally {
            slots.release();
        }
    }

    private ObjectNode run(String question, String preference, boolean admin, List<String> turns,
            java.util.function.Consumer<Object> send) {
        long start = System.nanoTime();
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(message("system", systemPrompt()));
        if (!turns.isEmpty())
            messages.add(message("user", "以下为历史对话，仅用于理解指代和沿用筛选条件，数值需重新查询。\n"
                    + String.join("\n", turns)));
        messages.add(message("user", question));
        List<Map<String, Object>> calls = new ArrayList<>();
        List<Map<String, Object>> collected = new ArrayList<>();
        List<Map<String,Object>> metadata = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        Set<String> warnings = new LinkedHashSet<>();
        ExactReport exact = admin ? ExactReport.match(question) : null;
        String content;
        if (exact != null) {
            long begin = System.nanoTime();
            var data = queries.analyst(exact.query());
            Map<String,Object> record = Map.of("tool", AnalystSql.NAME, "parameters", exact.query().parameters(),
                    "rowCount", data.get("rowCount"), "truncated", false, "ms", (System.nanoTime()-begin)/1_000_000);
            calls.add(record);
            send.accept(record);
            collected.add(data);
            warnings.addAll(strings(data.get("warnings")));
            var rows = (List<?>) data.get("rows");
            String answer = rows.isEmpty() ? "暂无数据。" : exact.answer((Map<?,?>) rows.getFirst());
            content = json.createObjectNode().put("status","SUCCESS").put("answer",answer).put("chartType","TABLE").toString();
        } else content = com.flightdelayinsurance.module.ai.AgentLoop.run(messages, settings.maxToolCalls(),
                history -> {
                    if (!collected.isEmpty()) send.accept(Map.of("phase", "正在解读查询结果"));
                    if (!collected.isEmpty() && send != NO_EVENTS
                            && "api.deepseek.com".equalsIgnoreCase(URI.create(settings.base()).getHost()))
                        return stream(requestBody(history, true, false, admin), send);
                    return chat(history, true, false, admin);
                }, call -> {
            String name = call.path("function").path("name").asText("");
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("tool", name);
            try {
                JsonNode arguments = json.readTree(call.path("function").path("arguments").asText("{}"));
                long begin = System.nanoTime();
                Map<String, Object> data;
                Map<String, String> parameters;
                if (admin && AnalystSql.NAME.equals(name)) {
                    var query = AnalystSql.parse(arguments);
                    parameters = query.parameters();
                    data = queries.analyst(query);
                } else {
                    parameters = AgentTools.normalize(name, arguments);
                    AgentTools.applyIntent(question, name, parameters, !turns.isEmpty());
                    queries.plan(name, parameters);
                    data = queries.execute(name, parameters);
                }
                record.put("parameters", parameters);
                record.put("rowCount", data.get("rowCount"));
                record.put("truncated", data.get("truncated"));
                record.put("ms", (System.nanoTime() - begin) / 1_000_000);
                calls.add(record);
                send.accept(record);
                if (parameters.containsKey("operation")) metadata.add(data);
                else collected.add(data);
                warnings.addAll(strings(data.get("warnings")));
                return toolContent(data);
            } catch (BusinessException e) {
                String type = e.getStatus() == HttpStatus.BAD_REQUEST ? AMBIGUOUS : SERVICE;
                record.put("error", e.getMessage());
                record.put("errorType", type);
                record.put("arguments", call.path("function").path("arguments").asText(""));
                calls.add(record);
                send.accept(Map.of("tool", name, "errorType", type));
                failures.add(type);
                return error(e.getMessage());
            } catch (IOException e) {
                record.put("error", "工具参数不是合法 JSON");
                record.put("errorType", AMBIGUOUS);
                calls.add(record);
                failures.add(AMBIGUOUS);
                return error("工具参数不是合法 JSON");
            }
        });
        List<Map<String, Object>> usable = collected.stream().filter(AgentFacts::hasRows).toList();
        if (usable.isEmpty() && collected.isEmpty() && !metadata.isEmpty() && failures.isEmpty()) {
            String answer = !warnings.isEmpty() ? String.join(" ",warnings) : parseReply(content).path("answer").asText("");
            if (answer.isBlank()) answer = "已读取授权目录或查询计划。";
            ObjectNode result = noResultReply("SUCCESS",answer,calls,start);
            result.remove("clarification");
            result.set("warnings",json.valueToTree(warnings));
            result.set("metadata",json.valueToTree(metadata));
            return result;
        }
        if (usable.isEmpty()) return noResult(calls, failures, start);
        var results = usable;
        if (content == null || content.isBlank()) {
            messages.add(message("user", "请直接输出最终结论，不要再调用工具。"));
            content = chat(messages, false, true, admin).path("choices").path(0).path("message").path("content").asText("");
        }

        ObjectNode reply = parseReply(content);
        String status = reply.path("status").asText("SUCCESS").toUpperCase(Locale.ROOT);
        if (!STATUS.contains(status)) status = "SUCCESS";
        String answer = reply.path("answer").asText("").strip();
        String clarification = reply.path("clarification").asText("").strip();
        Map<String, Object> last = results.getLast();
        if ("NEED_CLARIFICATION".equals(status)) {
            if (clarification.isEmpty()) clarification = answer.isEmpty() ? "请补充统计区间、统计对象或指标。" : answer;
            answer = clarification;
        } else {
            // 模型可以引用工具返回的真实数值并做合理推导，这里不再做正则核验或数字剔除。
            if (answer.isEmpty()) warnings.add("模型未给出分析，仅返回数据库统计结果");
        }
        // 结算数据不是 BTS 实测，披露由服务端兜底，不依赖模型是否照做。
        if (results.stream().anyMatch(row -> "SIMULATED".equals(row.get("dataSource"))))
            answer = cashDisclosure(answer, ReportSql.CASH);
        else answer = cashDisclosure(answer, String.valueOf(last.get("tool")));

        ObjectNode out = json.createObjectNode();
        out.put("queryId", UUID.randomUUID().toString());
        out.put("status", status);
        out.put("answer", answer);
        if (!clarification.isEmpty()) out.put("clarification", clarification);
        out.put("model", settings.model());
        ArrayNode callNodes = out.putArray("toolCalls");
        for (Map<String, Object> call : calls) callNodes.add(json.valueToTree(call));
        ArrayNode resultNodes = out.putArray("results");
        for (Map<String, Object> result : results) resultNodes.add(json.valueToTree(result));
        // 关键指标始终由服务端按固定模板给出，前端可直接展示，不依赖模型表述。
        ArrayNode factNodes = out.putArray("facts");
        AgentFacts.conclusions(results, 5).forEach(factNodes::add);
        if (last != null) {
            String chartType = AgentChart.requested(question, preference, reply.path("chartType").asText("AUTO"));
            ArrayNode charts = out.putArray("charts");
            for (var result : results) {
                String tool = String.valueOf(result.get("tool"));
                String hint = tool.equals(last.get("tool")) ? reply.path("valueKey").asText(null) : null;
                var chart = AgentChart.build(tool, rowsOf(result), columnsOf(result), chartType, null,
                        AgentChart.metric(question, tool, hint));
                if (result.get("parameters") instanceof Map<?,?> params)
                    chart.put("range", params.get("dateFrom") + " 至 " + params.get("dateTo") + "（不含）");
                charts.add(chart);
            }
            // 保留旧客户端的单图字段，多组结果由 charts 逐项对应 results。
            out.set("chart", charts.get(charts.size()-1));
            out.put("dataAsOf", String.valueOf(last.get("dataAsOf")));
            out.put("rowCount", ((Number) last.get("rowCount")).intValue());
        } else {
            out.put("rowCount", 0);
        }
        ArrayNode warnNodes = out.putArray("warnings");
        for (String warning : warnings) warnNodes.add(warning);
        out.put("latencyMs", (System.nanoTime() - start) / 1_000_000);
        LOG.info("精算问答 {} 工具 {} 次 状态 {} {} ms", out.path("queryId").asText(), calls.size(), status,
                out.path("latencyMs").asLong());
        return out;
    }

    /**
     * 没有任何有效查询结果时的统一出口：参数不明确与查询无结果都由服务端给出提示，
     * 一律不采用模型生成的具体数值；全部工具都是服务异常时直接 503，交前端回退受控接口。
     */
    private ObjectNode noResult(List<Map<String, Object>> calls, List<String> failures, long start) {
        long succeeded = calls.stream().filter(call -> !call.containsKey("error")).count();
        if (succeeded > 0) return noResultReply("NEED_CLARIFICATION", NO_DATA_HINT, calls, start);
        if (failures.contains(AMBIGUOUS)) return noResultReply("NEED_CLARIFICATION", CLARIFY_HINT, calls, start);
        if (!failures.isEmpty())
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "分析从库查询失败，请稍后重试或改用受控统计接口");
        return noResultReply("NEED_CLARIFICATION", CLARIFY_HINT, calls, start);
    }

    private ObjectNode noResultReply(String status, String message, List<Map<String, Object>> calls, long start) {
        ObjectNode out = json.createObjectNode();
        out.put("queryId", UUID.randomUUID().toString());
        out.put("status", status);
        out.put("answer", message);
        out.put("clarification", message);
        out.put("model", settings.model());
        ArrayNode callNodes = out.putArray("toolCalls");
        for (Map<String, Object> call : calls) callNodes.add(json.valueToTree(call));
        out.putArray("results");
        out.putArray("facts");
        out.put("rowCount", 0);
        out.putArray("warnings").add("本次没有任何可用的统计结果，已跳过模型结论");
        out.put("latencyMs", (System.nanoTime() - start) / 1_000_000);
        LOG.info("精算问答 {} 无可用结果 状态 {} {} ms", out.path("queryId").asText(), status,
                out.path("latencyMs").asLong());
        return out;
    }

    private JsonNode chat(List<ObjectNode> messages, boolean tools, boolean jsonMode, boolean admin) {
        ObjectNode body = requestBody(messages, tools, jsonMode, admin);
        try {
            return post(settings.base() + "/chat/completions", body);
        } catch (BusinessException e) {
            if (!jsonMode || e.getStatus() != HttpStatus.BAD_REQUEST) throw e;
            body.remove("response_format");
            return post(settings.base() + "/chat/completions", body);
        }
    }

    private ObjectNode requestBody(List<ObjectNode> messages, boolean tools, boolean jsonMode, boolean admin) {
        ObjectNode body = json.createObjectNode();
        body.put("model", settings.model());
        body.put("temperature", settings.temperature());
        // 工具调用轮次只回传结构化结果，不保留推理内容。
        if ("api.deepseek.com".equalsIgnoreCase(URI.create(settings.base()).getHost()))
            body.putObject("thinking").put("type", "disabled");
        ArrayNode list = body.putArray("messages");
        for (ObjectNode item : messages) list.add(item);
        if (tools) {
            ArrayNode definitions = body.putArray("tools");
            for (AgentTools.Tool tool : AgentTools.ALL) definitions.add(tool.wire());
            if (admin) definitions.add(AgentTools.SQL.wire());
            body.put("tool_choice", "auto");
        }
        if (jsonMode) body.putObject("response_format").put("type", "json_object");
        return body;
    }

    private JsonNode stream(ObjectNode body, java.util.function.Consumer<Object> send) {
        var builder = HttpRequest.newBuilder(URI.create(settings.base() + "/chat/completions"))
                .timeout(Duration.ofMillis(settings.timeoutMs())).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.put("stream", true).toString()));
        if (settings.key() != null && !settings.key().isBlank())
            builder.header("Authorization", "Bearer " + settings.key());
        try {
            var response = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var input = response.body()) {
                if (response.statusCode() != 200)
                    throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "分析模型流式请求失败");
                var timeout = java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try { input.close(); } catch (IOException ignored) { }
                }, java.util.concurrent.CompletableFuture.delayedExecutor(settings.timeoutMs(),
                        java.util.concurrent.TimeUnit.MILLISECONDS));
                try {
                    return new ModelStream(json, send).read(input);
                } finally {
                    timeout.cancel(false);
                }
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "模型请求中断");
        } catch (IOException failure) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "模型响应未完成");
        }
    }

    private JsonNode post(String url, ObjectNode body) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(settings.timeoutMs()))
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
            if (settings.key() != null && !settings.key().isEmpty())
                builder.header("Authorization", "Bearer " + settings.key());
            HttpResponse<String> response = CLIENT.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = response.statusCode();
            if (code < 200 || code >= 300) {
                if (code == 429) throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS, "分析模型限流，请稍后重试");
                if (code == 401 || code == 403)
                    throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "分析模型鉴权失败");
                if (code == 400 || code == 422)
                    throw new BusinessException(HttpStatus.BAD_REQUEST, "分析模型拒绝了请求格式");
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "分析模型调用失败（HTTP " + code + "）");
            }
            JsonNode root = json.readTree(response.body());
            if (root == null || !root.isObject() || !root.path("choices").isArray())
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "分析模型返回格式无效");
            return root;
        } catch (HttpTimeoutException e) {
            throw new BusinessException(HttpStatus.GATEWAY_TIMEOUT, "分析模型响应超时");
        } catch (IOException e) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "分析模型服务不可达");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "分析模型请求被中断");
        }
    }

    private String systemPrompt() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        return "你是航延险精算分析助手，只能通过给定工具查询只读统计视图。\n"
                + "规则：\n"
                + "1. 只能依据工具返回的数据作答：可以引用工具返回的真实数值、比例与派生比较，"
                + "但禁止编造、改写或替换为工具结果中不存在的数字，也不得把不同分组或不同指标的数值互换。\n"
                + "2. 可以基于工具结果做合理推导与解释，但不得给出无依据的因果归因；"
                + "归因结论必须有对应工具的归因数据支撑。\n"
                + "3. 根据返回结果继续查询，避免重复；遇到截断要注明范围；日期区间、统计对象或口径不明确时，"
                + "status 输出 NEED_CLARIFICATION 并说明需要补充什么。\n"
                + "4. 历史航班覆盖 [2024-01-01,2026-01-01)，包括 2025-12-31，dateTo 不含当天，今天是 " + today
                + "。用户未给区间时，默认最近 30 天为 [2025-12-02,2026-01-01)。按产品赔付比使用 PRODUCT，天气累计分钟排名用 MINUTES，严重天气占比用 RATE。跨年对比按年分别调用一次相同工具。\n"
                + "5. 延误口径为到达晚点 ≥ 15 分钟；取消与改降单独计数。有效样本偏少时要提示低样本。\n"
                + "6. 结算赔付比来自模拟资金流水（SIMULATED），解释时必须说明不是 BTS 实测数据。\n"
                + "7. 最终只输出 JSON：{\"status\":\"SUCCESS 或 NEED_CLARIFICATION\",\"answer\":\"基于工具数据的中文分析\","
                + "\"clarification\":null 或待补充信息,\"chartType\":\"BAR|LINE|PIE|TABLE\","
                + "\"categoryKey\":\"分类字段\",\"valueKey\":\"数值字段\"}。";
    }

    private ObjectNode message(String role, String content) {
        ObjectNode message = json.createObjectNode();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    private String error(String message) {
        ObjectNode node = json.createObjectNode();
        node.put("error", message == null ? "工具执行失败" : message);
        return node.toString();
    }

    @SuppressWarnings("unchecked")
    private String toolContent(Map<String, Object> data) {
        ObjectNode brief = json.createObjectNode();
        brief.put("tool", AnalystSql.MONEY.equals(data.get("tool")) ? AnalystSql.NAME : String.valueOf(data.get("tool")));
        brief.set("dataSource", json.valueToTree(data.get("dataSource")));
        brief.set("parameters", json.valueToTree(data.get("parameters")));
        brief.put("dataAsOf", String.valueOf(data.get("dataAsOf")));
        brief.put("rowCount", ((Number) data.get("rowCount")).intValue());
        brief.put("truncated", Boolean.TRUE.equals(data.get("truncated")));
        brief.set("columns", json.valueToTree(data.get("columns")));
        ArrayNode rows = brief.putArray("rows");
        List<Map<String, Object>> all = (List<Map<String, Object>>) data.get("rows");
        for (int i = 0; i < all.size(); i++)
            rows.add(json.valueToTree(all.get(i)));
        ArrayNode warns = brief.putArray("warnings");
        for (String warning : strings(data.get("warnings"))) warns.add(warning);
        return brief.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rowsOf(Map<String, Object> data) {
        return (List<Map<String, Object>>) data.get("rows");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> columnsOf(Map<String, Object> data) {
        return (List<Map<String, String>>) data.get("columns");
    }

    private static Collection<String> strings(Object value) {
        if (value instanceof Collection<?> items) {
            List<String> out = new ArrayList<>();
            for (Object item : items) if (item != null) out.add(String.valueOf(item));
            return out;
        }
        return List.of();
    }

    /** 兼容模型直接输出 JSON、带代码块或纯文本三种情况。 */
    static ObjectNode parseReply(String content, ObjectMapper json) {
        if (content == null || content.isBlank()) return json.createObjectNode();
        String text = content.strip();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                JsonNode node = json.readTree(text.substring(start, end + 1));
                if (node != null && node.isObject()) return (ObjectNode) node;
            } catch (IOException ignored) {
                // 非 JSON 时按纯文本结论处理
            }
        }
        ObjectNode out = json.createObjectNode();
        out.put("status", "SUCCESS");
        out.put("answer", text);
        return out;
    }

    private ObjectNode parseReply(String content) {
        return parseReply(content, json);
    }

    /** 不依赖模型的确定性摘要：区间、行数与首行指标，用于服务端事实为空时兜底展示。 */

    @SuppressWarnings("unchecked")
    static String summary(List<Map<String, Object>> results) {
        if (results.isEmpty()) return "未获得可用的统计结果，请补充统计区间或统计对象。";
        Map<String, Object> data = results.getLast();
        List<Map<String, Object>> dataRows = rowsOf(data);
        Map<String, String> parameters = (Map<String, String>) data.get("parameters");
        String tool = String.valueOf(data.get("tool"));
        StringBuilder text = new StringBuilder();
        if (parameters != null && parameters.get("dateFrom") != null && parameters.get("dateTo") != null)
            text.append(parameters.get("dateFrom")).append(" 至 ").append(parameters.get("dateTo")).append("，");
        text.append("共返回 ").append(((Number) data.get("rowCount")).intValue()).append(" 行统计结果");
        String categoryKey = AgentChart.category(tool, dataRows, null);
        String valueKey = AgentChart.value(tool, dataRows, null);
        if (categoryKey != null && valueKey != null && !dataRows.isEmpty()) {
            Map<String, Object> top = dataRows.getFirst();
            Object label = top.get(categoryKey);
            Object value = top.get(valueKey);
            if (label != null && value instanceof Number number) {
                text.append("；首项 ").append(label).append(" 为 ").append(format(valueKey, number.doubleValue()));
            }
        }
        if (ReportSql.CASH.equals(tool)) text.append("（模拟资金流水）");
        return text.append("。").toString();
    }

    /** 结算类回答必须带模拟资金说明，模型漏写时由服务端补上。 */
    static String cashDisclosure(String answer, String tool) {
        if (answer == null || !ReportSql.CASH.equals(tool)) return answer;
        if (answer.contains("模拟")) return answer;
        return answer + "（结算数据为模拟资金流水，并非 BTS 实测。）";
    }

    private static String format(String key, double value) {
        if (key.endsWith("Rate") || key.endsWith("Ratio") || key.endsWith("Share"))
            return BigDecimal.valueOf(value * 100).setScale(1, RoundingMode.HALF_UP).toPlainString() + "%";
        if (key.endsWith("Minutes"))
            return BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros()
                    .toPlainString() + " 分钟";
        if (key.endsWith("Amount"))
            return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).toPlainString() + " 元";
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }
}
