package com.flightdelayinsurance.module.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.regex.Pattern;
import static com.flightdelayinsurance.common.Inputs.bad;

/** 小型只读查询语言。先解析成独立节点，再从已登记的列名、函数和操作符编译预处理语句。 */
record AnalystSql(ReportSql.Plan plan, Map<String,String> parameters, List<Map<String,Object>> metadata) {
    static final String NAME = "execute_sql";
    static final String MONEY = "settlement_aggregate";
    static final String HELP = """
            管理员只读 SQL。SHOW TABLES、DESCRIBE 视图、SHOW INDEX FROM 视图、EXPLAIN SELECT。
            v_analytics_rollup 按航司每天，bts_carrier_code,flight_date,total,eligible,delay_count,cancelled,diverted。
            v_analytics_rollup_routes 按航线每天，origin_code,destination_code（机场三字码），flight_date 和相同指标。禁止猜机场编号，按三字码过滤。
            v_analytics_settlement_product_daily 模拟资金，product_code,settled_on,premium_amount,payout_amount,premium_count,payout_count。
            若执行计划权限不足，仍可继续普通 SELECT 统计，不得编造执行计划。
            视图已在服务端限定每日粒度和CNY，不需要额外的grain或currency字段。日期区间左闭右开。
            支持聚合、算术、CASE、JOIN ON、HAVING、子查询、非递归CTE、窗口排名、ORDER BY、LIMIT。标识符用英文，不加引号，字符串用单引号。
            总量、比率、分组后再计数等均在 SQL 内完成，不心算。每个表达式请用 AS 起唯一别名。禁止 SELECT 星号。
            total 为班次，eligible 为有效到达班次，delay_count 为晚到至少15分钟班次。COUNT(*) 仅计汇总行。资金单位元。
            """;
    record View(String name, String date, String filter, List<String> dims, List<String> metrics, String grain) {
        boolean money() { return date.equals("settled_on"); }
        // 航线逻辑目录映射到带三字码的同源日汇总视图。
        String source() { return name.equals("v_analytics_rollup_routes") ? "v_analytics_rollup" : name; }
    }
    private static final List<String> FLIGHTS = List.of("total","eligible","delay_count","cancelled","diverted");
    static final List<View> VIEWS = List.of(
            new View("v_analytics_rollup","flight_date","grain='C'",List.of("bts_carrier_code"),FLIGHTS,"航司日"),
            new View("v_analytics_rollup_routes","flight_date","grain='D'",List.of("origin_code","destination_code","origin_airport_id","destination_airport_id"),FLIGHTS,"航线日"),
            new View("v_analytics_settlement_product_daily","settled_on","currency='CNY'",List.of("product_code"),
                    List.of("premium_amount","payout_amount","premium_count","payout_count"),"模拟产品日"));
    static View view(String name) {
        return VIEWS.stream().filter(v -> v.name.equals(name)).findFirst().orElseThrow(() -> bad("只允许 SHOW TABLES 列出的视图"));
    }
    private static AnalystSql info(List<Map<String,Object>> rows) {
        return new AnalystSql(null, Map.of("operation","catalog"), rows);
    }

    static AnalystSql parse(JsonNode arguments) {
        if (arguments==null || arguments.size()!=1 || !arguments.path("sql").isTextual()) throw bad("需要单个 sql 字符串");
        String raw=arguments.path("sql").asText().strip();
        String lower=raw.toLowerCase(Locale.ROOT);
        if (lower.startsWith("select") || lower.startsWith("with") || lower.startsWith("explain"))
            return new ReadQuery(raw).compile();
        var tokens = new Tokens(raw);
        if (tokens.take("show")) {
            if (tokens.take("tables")) {
                tokens.end();
                return info(VIEWS.stream().map(v -> Map.<String,Object>of("view",v.name,"grain",v.grain)).toList());
            }
            tokens.need("index"); tokens.need("from");
            var v = view(tokens.next()); tokens.end();
            return info(List.of(Map.of("view",v.name,"note","授权视图没有独立索引。使用 EXPLAIN SELECT 查看实际访问方式。")));
        }
        if (tokens.take("describe") || tokens.take("desc")) {
            var v = view(tokens.next()); tokens.end();
            List<Map<String,Object>> rows = new ArrayList<>();
            rows.add(Map.of("column",v.date,"type","DATE","usage","日期范围，左闭右开"));
            for (String d : v.dims) rows.add(Map.of("column",d,"type",d.endsWith("_id")?"BIGINT":"文本","usage","分组或等值过滤"));
            for (String m : v.metrics) rows.add(Map.of("column",m,"type",m.endsWith("_amount")?"DECIMAL":"整数","usage","聚合指标"));
            return info(rows);
        }
        throw bad("请使用目录命令或只读查询");
    }

    private static final class Tokens {
        private static final Pattern TOKEN = Pattern.compile("'[A-Za-z0-9-]{1,20}'|[a-zA-Z_][a-zA-Z_0-9]*|[0-9]+|>=|[=<(,)*]");
        private final ArrayDeque<String> tokens = new ArrayDeque<>();
        Tokens(String source) {
            if (source.length()>1500) throw bad("查询过长");
            var matcher=TOKEN.matcher(source);
            for (int i=0;i<source.length();) {
                if (Character.isWhitespace(source.charAt(i))) { i++; continue; }
                if (!matcher.region(i,source.length()).lookingAt()) throw bad("查询包含不支持的符号");
                tokens.add(matcher.group().toLowerCase(Locale.ROOT));
                i=matcher.end();
            }
        }
        boolean take(String word) {
            if (!word.equals(tokens.peek())) return false;
            tokens.remove(); return true;
        }
        void need(String word) { if (!take(word)) throw bad("查询需要 "+word); }
        String next() { if (tokens.isEmpty()) throw bad("查询不完整"); return tokens.remove(); }
        void end() { if (!tokens.isEmpty()) throw bad("不支持的查询子句"); }
    }
}
