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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 精算分析的自然语言入口：模型只在六个只读工具内选择，参数经服务端收敛后交给固定 SQL 模板，
 * 最终数值、图表与告警均来自查询结果，模型回答需通过数值核验。
 */
@Service
@Profile("business")
public class AnalyticsAgentService {
    private static final Logger LOG = LoggerFactory.getLogger(AnalyticsAgentService.class);
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Set<String> STATUS = Set.of("SUCCESS", "NEED_CLARIFICATION");
    private static final Set<String> DOMAIN_NUMBERS = Set.of("15", "30", "2024", "2025", "2026");
    /** 工具失败分类：参数不明确与查询服务异常需要给用户完全不同的处置建议。 */
    private static final String AMBIGUOUS = "AMBIGUOUS";
    private static final String SERVICE = "SERVICE";
    private static final String CLARIFY_HINT = "统计条件不完整或参数不被接受，请补充日期区间、统计对象与指标，"
            + "例如“2025 年各航司准点率”。";
    private static final String NO_DATA_HINT = "所选区间与筛选条件下没有匹配的历史航班记录，请调整日期区间或筛选条件。";
    private static final int CONTEXT_ROWS = 20;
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
    String[] allowed() {
        return settings.allowed();
    }

    public ObjectNode ask(String question, String preference) {
        if (!settings.configured())
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "精算分析模型未配置，仍可使用受控统计接口");
        if (!queries.configured())
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "分析从库未就绪，请稍后重试");
        if (!slots.tryAcquire())
            throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS, "分析助手正在处理其他问题");
        try {
            return run(question, preference);
        } finally {
            slots.release();
        }
    }

    private ObjectNode run(String question, String preference) {
        long start = System.nanoTime();
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(message("system", systemPrompt()));
        messages.add(message("user", question));
        List<Map<String, Object>> calls = new ArrayList<>();
        List<Map<String, Object>> results = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        Set<String> warnings = new LinkedHashSet<>();
        String content = null;

        for (int turn = 0; turn <= settings.maxToolCalls() && content == null; turn++) {
            JsonNode response = chat(messages, true, false);
            JsonNode reply = response.path("choices").path(0).path("message");
            if (!reply.isObject()) throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "分析模型返回格式无效");
            JsonNode toolCalls = reply.path("tool_calls");
            if (!toolCalls.isArray() || toolCalls.isEmpty()) {
                content = reply.path("content").asText("");
                break;
            }
            messages.add((ObjectNode) reply);
            for (JsonNode call : toolCalls) {
                String callId = call.path("id").asText("");
                String name = call.path("function").path("name").asText("");
                if (calls.size() >= settings.maxToolCalls()) {
                    messages.add(toolMessage(callId, error("已达到单次问答的工具调用上限，请基于已有结果作答")));
                    continue;
                }
                Map<String, Object> record = new LinkedHashMap<>();
                record.put("tool", name);
                try {
                    JsonNode arguments = json.readTree(call.path("function").path("arguments").asText("{}"));
                    Map<String, String> parameters = AgentTools.normalize(name, arguments);
                    queries.plan(name, parameters);
                    long begin = System.nanoTime();
                    Map<String, Object> data = queries.execute(name, parameters);
                    record.put("parameters", parameters);
                    record.put("rowCount", data.get("rowCount"));
                    record.put("truncated", data.get("truncated"));
                    record.put("ms", (System.nanoTime() - begin) / 1_000_000);
                    calls.add(record);
                    results.add(data);
                    warnings.addAll(strings(data.get("warnings")));
                    messages.add(toolMessage(callId, toolContent(data)));
                } catch (BusinessException e) {
                    String type = e.getStatus() == HttpStatus.BAD_REQUEST ? AMBIGUOUS : SERVICE;
                    record.put("error", e.getMessage());
                    record.put("errorType", type);
                    record.put("arguments", call.path("function").path("arguments").asText(""));
                    calls.add(record);
                    failures.add(type);
                    messages.add(toolMessage(callId, error(e.getMessage())));
                } catch (IOException e) {
                    record.put("error", "工具参数不是合法 JSON");
                    record.put("errorType", AMBIGUOUS);
                    calls.add(record);
                    failures.add(AMBIGUOUS);
                    messages.add(toolMessage(callId, error("工具参数不是合法 JSON")));
                }
            }
        }
        // 没有任何可用查询结果时不消耗第二次模型调用：统计结论必须来自服务端固定模板。
        List<Map<String, Object>> usable = results.stream().filter(AgentFacts::hasRows).toList();
        if (usable.isEmpty()) return noResult(calls, failures, start);
        results = usable;
        if (content == null || content.isBlank()) {
            messages.add(message("user", "请直接输出最终结论，不要再调用工具。"));
            content = chat(messages, false, true).path("choices").path(0).path("message").path("content").asText("");
        }

        ObjectNode reply = parseReply(content);
        String status = reply.path("status").asText("SUCCESS").toUpperCase(Locale.ROOT);
        if (!STATUS.contains(status)) status = "SUCCESS";
        String answer = reply.path("answer").asText("").strip();
        String clarification = reply.path("clarification").asText("").strip();
        Map<String, Object> last = results.getLast();
        String analysis = "";
        if ("NEED_CLARIFICATION".equals(status)) {
            if (clarification.isEmpty()) clarification = answer.isEmpty() ? "请补充统计区间、统计对象或指标。" : answer;
            answer = clarification;
        } else {
            // 统计数值统一由服务端事实给出，模型回答只保留不含数字的定性解释。
            AgentFacts.Narrative narrative = AgentFacts.qualitative(answer);
            analysis = narrative.text();
            if (narrative.dropped()) warnings.add("模型回答中的统计数字已丢弃，数值统一采用服务端指标");
            if (analysis.isEmpty()) warnings.add("模型未给出可用的定性解释，仅展示服务端指标");
            else if (!grounded(analysis, results)) {
                analysis = "";
                warnings.add("模型定性解释未通过指标级核验，已丢弃");
            }
            answer = factsText(analysis, results);
        }
        // 结算数据不是 BTS 实测，披露由服务端兜底，不依赖模型是否照做。
        answer = cashDisclosure(answer, last == null ? null : String.valueOf(last.get("tool")));

        ObjectNode out = json.createObjectNode();
        out.put("queryId", UUID.randomUUID().toString());
        out.put("status", status);
        out.put("answer", answer);
        if (!analysis.isEmpty()) out.put("analysis", analysis);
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
            out.set("chart", AgentChart.build(String.valueOf(last.get("tool")), rowsOf(last),
                    columnsOf(last), preference, reply.path("categoryKey").asText(null),
                    reply.path("valueKey").asText(null)));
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

    private JsonNode chat(List<ObjectNode> messages, boolean tools, boolean jsonMode) {
        ObjectNode body = requestBody(messages, tools, jsonMode);
        try {
            return post(settings.base() + "/chat/completions", body);
        } catch (BusinessException e) {
            if (!jsonMode || e.getStatus() != HttpStatus.BAD_REQUEST) throw e;
            body.remove("response_format");
            return post(settings.base() + "/chat/completions", body);
        }
    }

    private ObjectNode requestBody(List<ObjectNode> messages, boolean tools, boolean jsonMode) {
        ObjectNode body = json.createObjectNode();
        body.put("model", settings.model());
        body.put("temperature", settings.temperature());
        ArrayNode list = body.putArray("messages");
        for (ObjectNode item : messages) list.add(item);
        if (tools) {
            ArrayNode definitions = body.putArray("tools");
            for (AgentTools.Tool tool : AgentTools.ALL) definitions.add(tool.wire());
            body.put("tool_choice", "auto");
        }
        if (jsonMode) body.putObject("response_format").put("type", "json_object");
        return body;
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
                + "1. 统计数值由服务端按工具结果统一给出，answer 里不要出现任何具体数字、百分比或金额，"
                + "只写定性判断（例如“A 航司的准点表现好于 B 航司”）；禁止编造或推算工具结果中没有的结论。\n"
                + "2. 单次问答最多调用 " + settings.maxToolCalls() + " 次工具；日期区间、统计对象或口径不明确时，"
                + "status 输出 NEED_CLARIFICATION 并说明需要补充什么。\n"
                + "3. 历史航班覆盖 2024-01-01 至 2025-12-31（UTC 航班日期，区间不含截止日），今天是 " + today
                + "。用户未给区间时，默认取覆盖范围内最近 30 天。\n"
                + "4. 延误口径为到达晚点 ≥ 15 分钟；取消与改降单独计数。有效样本偏少时要在定性解释里提示低样本。\n"
                + "5. 结算赔付比来自模拟资金流水（SIMULATED），解释时必须说明不是 BTS 实测数据。\n"
                + "6. 最终只输出 JSON：{\"status\":\"SUCCESS 或 NEED_CLARIFICATION\",\"answer\":\"不含数字的中文定性结论\","
                + "\"clarification\":null 或待补充信息,\"chartType\":\"BAR|LINE|PIE|TABLE\","
                + "\"categoryKey\":\"分类字段\",\"valueKey\":\"数值字段\"}。";
    }

    private ObjectNode message(String role, String content) {
        ObjectNode message = json.createObjectNode();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    private ObjectNode toolMessage(String id, String content) {
        ObjectNode message = json.createObjectNode();
        message.put("role", "tool");
        message.put("tool_call_id", id == null ? "" : id);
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
        brief.put("tool", String.valueOf(data.get("tool")));
        brief.set("parameters", json.valueToTree(data.get("parameters")));
        brief.put("dataAsOf", String.valueOf(data.get("dataAsOf")));
        brief.put("rowCount", ((Number) data.get("rowCount")).intValue());
        brief.put("truncated", Boolean.TRUE.equals(data.get("truncated")));
        brief.set("columns", json.valueToTree(data.get("columns")));
        ArrayNode rows = brief.putArray("rows");
        List<Map<String, Object>> all = (List<Map<String, Object>>) data.get("rows");
        for (int i = 0; i < Math.min(all.size(), CONTEXT_ROWS); i++)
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

    /** 回答中的每个数字都必须能在工具结果、参数或领域常量中找到，比例数字还要与所声明指标一致。 */
    static boolean grounded(String answer, List<Map<String, Object>> results) {
        if (answer == null || answer.isBlank()) return false;
        Set<String> allowed = new HashSet<>(DOMAIN_NUMBERS);
        for (Map<String, Object> result : results) {
            collect(result.get("rows"), allowed);
            collect(result.get("parameters"), allowed);
            collect(result.get("rowCount"), allowed);
            collect(result.get("causeCoverageRate"), allowed);
            collect(result.get("delayedFlights"), allowed);
            collect(result.get("causeKnownFlights"), allowed);
        }
        // 去掉千分位与全角百分号，“1,234 班”“42.1％”不应被判为未核验。
        String text = answer.replace('\uFF05', '%').replaceAll("(?<=\\d),(?=\\d)", "");
        Matcher matcher = NUMBER.matcher(text);
        while (matcher.find()) {
            String token = matcher.group();
            if (token.length() == 4 && token.matches("(19|20)\\d{2}")) continue;
            if (allowed.contains(plain(token))) continue;
            return false;
        }
        return AgentFacts.metricsMatch(answer, results);
    }

    private static void collect(Object value, Set<String> allowed) {
        if (value == null) return;
        if (value instanceof Number number) {
            double parsed = number.doubleValue();
            if (!Double.isFinite(parsed)) return;
            allowed.add(plain(BigDecimal.valueOf(parsed).toPlainString()));
            for (int scale = 0; scale <= 2; scale++)
                allowed.add(plain(BigDecimal.valueOf(parsed * 100).setScale(scale, RoundingMode.HALF_UP)
                        .toPlainString()));
        } else if (value instanceof Map<?, ?> map) {
            for (Object item : map.values()) collect(item, allowed);
        } else if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) collect(item, allowed);
        } else if (value instanceof String text && !text.isBlank() && text.length() <= 40) {
            Matcher matcher = NUMBER.matcher(text);
            while (matcher.find()) allowed.add(plain(matcher.group()));
        }
    }

    private static String plain(String token) {
        try {
            return new BigDecimal(token).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return token;
        }
    }

    /** 答案主体只使用服务端计算的事实，模型提供的定性解释附在后面，指标名与数值不可能错配。 */
    static String factsText(String analysis, List<Map<String, Object>> results) {
        List<String> facts = AgentFacts.conclusions(results, 5);
        StringBuilder text = new StringBuilder();
        if (facts.isEmpty()) text.append(summary(results));
        else text.append(String.join("；", facts)).append("。以上数值由服务端按固定模板计算。");
        if (analysis != null && !analysis.isEmpty()) text.append(' ').append(analysis);
        return text.toString();
    }

    /** 回退答案：只用服务端事实，不拼接模型文本。 */
    static String factsAnswer(List<Map<String, Object>> results) {
        return factsText("", results);
    }

    /** 不依赖模型的确定性摘要：区间、行数与首行指标。 */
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
