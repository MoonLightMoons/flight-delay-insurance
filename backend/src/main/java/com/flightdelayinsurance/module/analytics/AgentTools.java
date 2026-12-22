package com.flightdelayinsurance.module.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.flightdelayinsurance.common.Inputs.bad;

/** 只读统计工具的 JSON Schema 与参数收敛；模型只能在这份白名单内选择，SQL 模板始终由后端确定。 */
final class AgentTools {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final String RANGE = "数据覆盖 [2024-01-01,2026-01-01)，dateTo 不含当天。默认最近30天传 2025-12-02 和 2026-01-01。";

    record Tool(String name, String description, ObjectNode parameters) {
        ObjectNode wire() {
            ObjectNode node = JSON.createObjectNode();
            node.put("type", "function");
            ObjectNode function = node.putObject("function");
            function.put("name", name);
            function.put("description", description);
            function.set("parameters", parameters);
            return node;
        }
    }

    static final Tool FLIGHT_SQL = new Tool(FlightSql.NAME, FlightSql.FORMAT,
            new Schema().text("sql", "单条 SELECT").required("sql").done());

    static final Tool SQL = new Tool(SettlementSql.NAME, SettlementSql.FORMAT,
            new Schema().text("sql", "单条 SELECT").required("sql").done());

    static final List<Tool> ALL = List.of(
            new Tool(ReportSql.SEARCH, "按日期与航线筛选航班明细，最多返回 100 行，区间不超过 731 天。" + RANGE,
                    new Schema()
                            .text("dateFrom", "开始日期，含当天，YYYY-MM-DD")
                            .text("dateTo", "截止日期，不含，YYYY-MM-DD")
                            .text("originAirportId", "起飞机场编号，纯数字")
                            .text("destinationAirportId", "到达机场编号，纯数字")
                            .text("carrierId", "航司编号，纯数字")
                            .text("flightNumber", "航班号，如 AA9901")
                            .choice("status", "航班状态", "SCHEDULED", "DEPARTED", "ARRIVED", "CANCELLED", "DIVERTED")
                            .integer("limit", "返回行数上限，默认 20", 1, 100)
                            .required("dateFrom", "dateTo").done()),
            new Tool(ReportSql.ON_TIME, "按航司、按月或按日统计准点率与到达延误率；有效样本少于 30 班的行标记 lowSample。" + RANGE,
                    new Schema()
                            .text("dateFrom", "开始日期，含当天，YYYY-MM-DD")
                            .text("dateTo", "截止日期，不含，YYYY-MM-DD")
                            .choice("groupBy", "分组维度，默认 CARRIER", "CARRIER", "DAY", "MONTH")
                            .text("carrierId", "只统计指定航司，纯数字")
                            .text("flightNumber", "只统计指定航班号；使用时必须同时给 carrierId")
                            .integer("limit", "分组数量上限，默认 100", 1, 100)
                            .required("dateFrom", "dateTo").done()),
            new Tool(ReportSql.DELAY, "按航线统计到达延误率并排序，可按起降机场和航司过滤。" + RANGE,
                    new Schema()
                            .text("dateFrom", "开始日期，含当天，YYYY-MM-DD")
                            .text("dateTo", "截止日期，不含，YYYY-MM-DD")
                            .text("originAirportId", "起飞机场编号，纯数字")
                            .text("destinationAirportId", "到达机场编号，纯数字")
                            .text("carrierId", "航司编号，纯数字")
                            .integer("minSampleCount", "有效样本下限，默认 30", 1, 999999999)
                            .integer("limit", "航线数量上限，默认 10", 1, 100)
                            .required("dateFrom", "dateTo").done()),
            new Tool(ReportSql.CAUSES, "统计五类延误原因（承运人、天气、空管、安检、前序航班）的归因分钟与占比。" + RANGE,
                    new Schema()
                            .text("dateFrom", "开始日期，含当天，YYYY-MM-DD")
                            .text("dateTo", "截止日期，不含，YYYY-MM-DD")
                            .text("originAirportId", "起飞机场编号，纯数字")
                            .text("destinationAirportId", "到达机场编号，纯数字")
                            .text("carrierId", "航司编号，纯数字")
                            .integer("limit", "固定返回五类，取值 1 至 5", 1, 5)
                            .required("dateFrom", "dateTo").done()),
            new Tool(ReportSql.WEATHER, "按天气延误累计分钟数或严重天气占比排名；仅占比模式下天气延误必须严格超过阈值；天气未知班次单独计数。" + RANGE,
                    new Schema()
                            .text("dateFrom", "开始日期，含当天，YYYY-MM-DD")
                            .text("dateTo", "截止日期，不含，YYYY-MM-DD")
                            .choice("rankBy", "总时长排名用 MINUTES，严重天气占比用 RATE", "MINUTES", "RATE")
                            .integer("weatherThresholdMinutes", "严重天气阈值（分钟），默认 120", 0, 1440)
                            .integer("minSampleCount", "天气有效样本下限，默认 30", 1, 999999999)
                            .integer("limit", "航线数量上限，默认 5", 1, 100)
                            .required("dateFrom", "dateTo").done()),
            new Tool(ReportSql.CASH, "按产品、按日或按月统计模拟承保与理赔的现金赔付比（赔款÷保费），资金数据为 SIMULATED，不是 BTS 实测。" + RANGE,
                    new Schema()
                            .text("dateFrom", "结算开始日期，含当天，YYYY-MM-DD")
                            .text("dateTo", "结算截止日期，不含，YYYY-MM-DD")
                            .choice("currency", "币种，必填且仅支持 CNY", "CNY")
                            .choice("groupBy", "按产品用 PRODUCT，默认 MONTH", "MONTH", "DAY", "PRODUCT")
                            .integer("limit", "分组数量上限，默认 100", 1, 100)
                            .required("dateFrom", "dateTo", "currency").done()));

    static final java.time.LocalDate END_EXCLUSIVE = java.time.LocalDate.of(2026, 1, 1);

    // 用户给了日期时保留模型拆分的多个区间。默认窗口以快照末日为锚点。
    static void applyIntent(String question, String tool, Map<String,String> parameters) {
        applyIntent(question, tool, parameters, false);
    }

    static void applyIntent(String question, String tool, Map<String,String> parameters, boolean followUp) {
        String text = question.replaceAll("\\s+", "");
        boolean dated = text.matches(".*(?:[0-9]{4}|[年月周季]|每日|每天|昨天|今天|前天|历史|全部|全量|[0-9]+[日号]|[0-9一二三四五六七八九十两]+天).*");
        if ((!dated && !followUp) || text.matches(".*(?:最近|近|过去)(?:30|三十)天.*") && !text.matches(".*[0-9]{4}.*")) {
            parameters.put("dateFrom", END_EXCLUSIVE.minusDays(30).toString());
            parameters.put("dateTo", END_EXCLUSIVE.toString());
        }
        if (ReportSql.CASH.equals(tool) && text.matches(".*(?:按|每|各|不同|分).*产品.*"))
            parameters.put("groupBy", "PRODUCT");
        if (ReportSql.WEATHER.equals(tool) && text.matches(".*(?:总时长|累计时长|总分钟|分钟数|时长最多|时长最长).*")
                && !text.matches(".*(?:占比|比例|超过|大于).*")) {
            parameters.put("rankBy", "MINUTES");
            parameters.remove("weatherThresholdMinutes");
        }
    }

    private AgentTools() {
    }

    static Tool byName(String name) {
        for (Tool tool : ALL) if (tool.name().equals(name)) return tool;
        throw bad("不支持的分析工具");
    }

    /** 只把字符串与整数收敛成字符串；布尔、对象、数组、小数一律拒绝，交给 ReportSql 做语义校验。 */
    static Map<String, String> normalize(String name, JsonNode arguments) {
        byName(name);
        if (arguments != null && !arguments.isNull() && !arguments.isObject())
            throw bad("工具参数必须是 JSON 对象");
        Map<String, String> out = new LinkedHashMap<>();
        if (arguments == null || arguments.isNull()) return out;
        arguments.properties().forEach(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (value == null || value.isNull()) throw bad(key + " 不能为空");
            if (value.isTextual()) {
                if (value.asText().isBlank()) throw bad(key + " 不能为空");
                out.put(key, value.asText().strip());
            } else if (value.isIntegralNumber()) {
                out.put(key, value.bigIntegerValue().toString());
            } else if (value.isNumber() && value.decimalValue().stripTrailingZeros().scale() <= 0) {
                out.put(key, value.decimalValue().toBigIntegerExact().toString());
            } else {
                throw bad(key + " 参数类型应为字符串或整数");
            }
        });
        return out;
    }

    private static final class Schema {
        private final ObjectNode root = JSON.createObjectNode();
        private final ObjectNode properties;
        private final ArrayNode required;

        Schema() {
            root.put("type", "object");
            properties = root.putObject("properties");
            required = root.putArray("required");
            root.put("additionalProperties", false);
        }

        Schema text(String name, String description) {
            ObjectNode node = properties.putObject(name);
            node.put("type", "string");
            node.put("description", description);
            return this;
        }

        Schema choice(String name, String description, String... values) {
            ObjectNode node = properties.putObject(name);
            node.put("type", "string");
            node.put("description", description);
            ArrayNode enums = node.putArray("enum");
            for (String value : values) enums.add(value);
            return this;
        }

        Schema integer(String name, String description, int min, int max) {
            ObjectNode node = properties.putObject(name);
            node.put("type", "integer");
            node.put("description", description);
            node.put("minimum", min);
            node.put("maximum", max);
            return this;
        }

        Schema required(String... names) {
            for (String name : names) required.add(name);
            return this;
        }

        ObjectNode done() {
            return root;
        }
    }
}
