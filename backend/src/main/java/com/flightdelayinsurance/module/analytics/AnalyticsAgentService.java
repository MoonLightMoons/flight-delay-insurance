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

    @Autowired(required=false)
    private com.flightdelayinsurance.module.policy.rag.PolicyQuestionService policies;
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
        com.flightdelayinsurance.module.ai.AgentLoop.appendTurns(messages,turns);
        messages.add(message("user", question));
        List<Map<String, Object>> calls = new ArrayList<>();
        List<Map<String, Object>> collected = new ArrayList<>();
        List<Map<String,Object>> metadata = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        Set<String> warnings = new LinkedHashSet<>();
        var registry=new com.flightdelayinsurance.module.ai.ToolRegistry(send);
        var knowledge=admin && policies!=null && policies.configured()?policies.knowledge():null;
        if (knowledge!=null) knowledge.register(registry,"ALL");
        java.util.function.Function<Map<String,Object>,JsonNode> collect = data -> {
            if (data.get("parameters") instanceof Map<?,?> params && params.containsKey("operation")) metadata.add(data);
            else collected.add(data);
            warnings.addAll(strings(data.get("warnings")));
            return json.valueToTree(data);
        };
        for (var tool:AgentTools.ALL) registry.register(tool.wire(),args->{
            var params=AgentTools.normalize(tool.name(),args);
            queries.plan(tool.name(),params);
            return collect.apply(queries.execute(tool.name(),params));
        });
        if (admin) registry.register(AgentTools.SQL.wire(),args->collect.apply(queries.analyst(AnalystSql.parse(args))));
        var chartsByQuery = new java.util.IdentityHashMap<Map<String,Object>,ObjectNode>();
        if (admin) registry.add("build_chart","从本轮最近一次有效统计结果绘图，使用实际字段名，不接收模型提供的数值。",
                Map.of("type","BAR、LINE、PIE、TABLE","categoryKey","分类列","valueKey","数值列"),
                List.of("type","categoryKey","valueKey"),args -> {
                    if (collected.isEmpty() || !AgentFacts.hasRows(collected.getLast()))
                        throw com.flightdelayinsurance.common.Inputs.bad("没有可绘图的查询结果");
                    var data=collected.getLast();
                    String type=args.path("type").asText();
                    String category=args.path("categoryKey").asText(), value=args.path("valueKey").asText();
                    if (!AgentChart.TYPES.contains(type) || !rowsOf(data).getFirst().keySet().containsAll(List.of(category,value)))
                        throw com.flightdelayinsurance.common.Inputs.bad("请使用查询结果中已有的列及允许的图表类型");
                    var chart=AgentChart.build(String.valueOf(data.get("tool")),rowsOf(data),columnsOf(data),type,category,value);
                    chartsByQuery.put(data,chart);
                    return chart;
                });
        String content = com.flightdelayinsurance.module.ai.AgentLoop.run(messages, settings.maxToolCalls(),
                history -> {
                    if (!collected.isEmpty()) send.accept(Map.of("phase", "正在解读查询结果"));
                    if (!collected.isEmpty() && collected.stream().noneMatch(d->"SIMULATED".equals(d.get("dataSource")))
                            && calls.stream().noneMatch(c->"search_knowledge".equals(c.get("tool"))) && send != NO_EVENTS
                            && "api.deepseek.com".equalsIgnoreCase(URI.create(settings.base()).getHost()))
                        return stream(requestBody(history, true, false, registry.definitions()), send);
                    return chat(history, true, false, registry.definitions());
                }, call -> {
            String name = call.path("function").path("name").asText("");
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("tool", name);
            try {
                JsonNode arguments = json.readTree(call.path("function").path("arguments").asText("{}"));
                long begin = System.nanoTime();
                JsonNode data=registry.execute(name,arguments);
                if (data.has("parameters")) record.put("parameters",data.path("parameters"));
                record.put("rowCount",data.isArray()?data.size():data.path("rowCount").asInt());
                record.put("truncated",data.path("truncated").asBoolean());
                record.put("ms",(System.nanoTime()-begin)/1_000_000);
                calls.add(record);
                if (data.isObject() && data.has("tool")) {
                    ((ObjectNode)data).put("tool",name);
                    ((ObjectNode)data).remove(List.of("queryId","latencyMs"));
                }
                return data.toString();
            } catch (BusinessException e) {
                String type = e.getStatus() == HttpStatus.BAD_REQUEST ? AMBIGUOUS : SERVICE;
                record.put("error", e.getMessage());
                record.put("errorType", type);
                calls.add(record);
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
        var parsed=parseReply(content);
        var references=knowledge==null?json.createArrayNode():knowledge.citations(parsed.path("citations"));
        if (usable.isEmpty() && !references.isEmpty() && "SUCCESS".equals(parsed.path("status").asText())) {
            var bodies=new ArrayList<String>();
            references.forEach(row->bodies.add(row.path("body").asText()));
            var out=noResultReply("SUCCESS",String.join("\n",bodies),calls,start);
            out.remove("clarification"); out.putArray("warnings"); out.set("citations",references);
            return out;
        }
        if (usable.isEmpty() && collected.isEmpty() && failures.isEmpty() && "NEED_CLARIFICATION".equals(parsed.path("status").asText())) {
            var clarify=parsed.path("clarification").asText("");
            if (!clarify.isBlank() && clarify.length()<=250)
                return noResultReply("NEED_CLARIFICATION",clarify,calls,start);
        }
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
            content = chat(messages, false, true, registry.definitions()).path("choices").path(0).path("message").path("content").asText("");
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
            if (!AgentFacts.amountsSupported(answer,results,references)) {
                answer="金额未通过核验，请查看下方统计明细及已核验条款。";
                warnings.add("模型金额与证据不一致");
            }
            if (reply.path("citations").size()>0 && references.isEmpty()) {
                answer="无法核验条款引用，请以本次查询明细为准。";
                warnings.add("引用不属于当前检索结果");
            }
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
        out.set("citations",references);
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
                var chart = AgentChart.build(tool, rowsOf(result), columnsOf(result), chartType, reply.path("categoryKey").asText(null),
                        AgentChart.metric(question, tool, hint));
                if ("AUTO".equals(preference) && chartsByQuery.containsKey(result)) chart=chartsByQuery.get(result);
                if (result.get("parameters") instanceof Map<?,?> params && params.containsKey("dateFrom") && params.containsKey("dateTo"))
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

    private JsonNode chat(List<ObjectNode> messages, boolean tools, boolean jsonMode, ArrayNode definitions) {
        ObjectNode body = requestBody(messages, tools, jsonMode, definitions);
        try {
            return post(settings.base() + "/chat/completions", body);
        } catch (BusinessException e) {
            if (!jsonMode || e.getStatus() != HttpStatus.BAD_REQUEST) throw e;
            body.remove("response_format");
            return post(settings.base() + "/chat/completions", body);
        }
    }

    private ObjectNode requestBody(List<ObjectNode> messages, boolean tools, boolean jsonMode, ArrayNode definitions) {
        ObjectNode body = json.createObjectNode();
        body.put("model", settings.model());
        body.put("temperature", settings.temperature());
        // 工具调用轮次只回传结构化结果，不保留推理内容。
        if ("api.deepseek.com".equalsIgnoreCase(URI.create(settings.base()).getHost()))
            body.putObject("thinking").put("type", "disabled");
        ArrayNode list = body.putArray("messages");
        for (ObjectNode item : messages) list.add(item);
        if (tools) {
            body.set("tools", definitions);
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
                + "通过 execute_sql 在数据库内完成精确计算、总量、分组后计数和比例；专用工具适合常规报表。字段来自实际结果，按需提供 categoryKey 与 valueKey。"
                + "机场三字码请在航线日视图用 origin_code 和 destination_code 筛选，不得猜测机场或航司编号。不提供个人账户及余额查询，不可用保险条款代答，超出能力需澄清。问及保险条款时使用 search_knowledge，可与统计工具组合，最终 JSON 附 citations 数组，仅使用工具返回的相关 id。"
                + "规则：\n"
                + "1. 只能依据工具返回的数据作答：可以引用工具返回的真实数值、比例与派生比较，"
                + "但禁止编造、改写或替换为工具结果中不存在的数字，也不得把不同分组或不同指标的数值互换。\n"
                + "2. 可以基于工具结果做合理推导与解释，但不得给出无依据的因果归因；"
                + "归因结论必须有对应工具的归因数据支撑。\n"
                + "3. 根据返回结果继续查询，避免重复；遇到截断要注明范围；日期区间、统计对象或口径不明确时，"
                + "status 输出 NEED_CLARIFICATION 并说明需要补充什么。\n"
                + "4. 历史航班覆盖 [2024-01-01,2026-01-01)，包括 2025-12-31，dateTo 不含当天，今天是 " + today
                + "。用户未给区间时，默认最近 30 天为 [2025-12-02,2026-01-01)。按产品赔付比使用 PRODUCT，天气累计分钟排名用 MINUTES，严重天气占比用 RATE。\n"
                + "5. 延误口径为到达晚点 ≥ 15 分钟；取消与改降单独计数。有效样本偏少时要提示低样本。\n"
                + "6. 结算赔付比来自模拟资金流水（SIMULATED），解释时必须说明不是 BTS 实测数据。\n"
                + "7. 最终只输出 JSON：{\"status\":\"SUCCESS 或 NEED_CLARIFICATION\",\"answer\":\"基于工具数据的中文分析\","
                + "\"clarification\":null 或待补充信息,\"chartType\":\"BAR|LINE|PIE|TABLE\","
                + "\"citations\":[\"仅已引用的条款id\"],\"categoryKey\":\"分类字段\",\"valueKey\":\"数值字段\"}。";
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
