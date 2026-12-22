package com.flightdelayinsurance.module.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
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
            v_analytics_rollup_routes 按航线每天，origin_airport_id,destination_airport_id,flight_date 和相同指标。
            v_analytics_settlement_product_daily 模拟资金，product_code,settled_on,premium_amount,payout_amount,premium_count,payout_count。
            若执行计划权限不足，仍可继续普通 SELECT 统计，不得编造执行计划。
            系统自动限定日粒度和CNY。日期必填，例 SELECT SUM(total) FROM v_analytics_rollup WHERE flight_date >= '2025-12-01' AND flight_date < '2026-01-01'
            可选维度等值过滤、GROUP BY、ORDER BY 别名 DESC、LIMIT。支持多指标 SUM/MAX/MIN/AVG/COUNT(*)/COUNT(DISTINCT 维度)。
            COUNT(*) 是日汇总行数，航班总数必须 SUM(total)。总计请直接全局聚合，不对分组行心算。
            """;
    private record View(String name, String date, String filter, List<String> dims, List<String> metrics, String grain) {
        boolean money() { return date.equals("settled_on"); }
    }
    private static final List<String> FLIGHTS = List.of("total","eligible","delay_count","cancelled","diverted");
    private static final List<View> VIEWS = List.of(
            new View("v_analytics_rollup","flight_date","grain='C'",List.of("bts_carrier_code"),FLIGHTS,"航司日"),
            new View("v_analytics_rollup_routes","flight_date","grain='D'",List.of("origin_airport_id","destination_airport_id"),FLIGHTS,"航线日"),
            new View("v_analytics_settlement_product_daily","settled_on","currency='CNY'",List.of("product_code"),
                    List.of("premium_amount","payout_amount","premium_count","payout_count"),"模拟产品日"));
    private static View view(String name) {
        return VIEWS.stream().filter(v -> v.name.equals(name)).findFirst().orElseThrow(() -> bad("只允许 SHOW TABLES 列出的视图"));
    }
    private static AnalystSql info(List<Map<String,Object>> rows) {
        return new AnalystSql(null, Map.of("operation","catalog"), rows);
    }

    static AnalystSql parse(JsonNode arguments) {
        if (arguments==null || arguments.size()!=1 || !arguments.path("sql").isTextual()) throw bad("需要单个 sql 字符串");
        var tokens = new Tokens(arguments.path("sql").asText());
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
        boolean explain = tokens.take("explain");
        tokens.need("select");
        List<Field> fields = new ArrayList<>();
        do { fields.add(Field.read(tokens)); } while (tokens.take(","));
        tokens.need("from");
        View v = view(tokens.next());
        tokens.need("where");
        var filters = new LinkedHashMap<String,String>();
        do {
            String column = tokens.next();
            String op = tokens.next();
            if (!(column.equals(v.date) && List.of(">=","<").contains(op) || v.dims.contains(column) && op.equals("=")))
                throw bad("需要日期 >= 起日 AND 日期 < 止日，可追加维度等值过滤");
            String value = tokens.next();
            if (value.startsWith("'")) value = value.substring(1,value.length()-1);
            if (filters.putIfAbsent(column+op,value)!=null) throw bad("重复条件");
        } while (tokens.take("and"));
        List<String> groups = new ArrayList<>();
        if (tokens.take("group")) {
            tokens.need("by");
            do { groups.add(tokens.next()); } while (tokens.take(","));
        }
        String sort = null;
        boolean desc = false;
        if (tokens.take("order")) {
            tokens.need("by"); sort=tokens.next();
            desc=tokens.take("desc");
            if (!desc) tokens.take("asc");
        }
        int limit = 100;
        if (tokens.take("limit")) {
            String n = tokens.next();
            if (!n.matches("[1-9][0-9]?|100")) throw bad("LIMIT 取 1 到 100");
            limit=Integer.parseInt(n);
        }
        tokens.end();
        return compile(v,fields,filters,groups,sort,desc,limit,explain);
    }

    private record Field(String function, String column, String alias) {
        static Field read(Tokens t) {
            String name = t.next();
            String function = "";
            if (t.take("(")) {
                if (!Set.of("sum","max","min","avg","count").contains(name)) throw bad("不支持该函数");
                function=name;
                if (name.equals("count") && t.take("distinct")) function="distinct";
                name=t.next(); t.need(")");
            }
            return new Field(function,name,t.take("as") ? t.next() : null);
        }
    }

    private static AnalystSql compile(View v, List<Field> fields, Map<String,String> filters,
            List<String> groups, String sort, boolean desc, int limit, boolean explain) {
        LocalDate from, to;
        try {
            from=LocalDate.parse(filters.getOrDefault(v.date+">=",""));
            to=LocalDate.parse(filters.getOrDefault(v.date+"<",""));
        } catch (DateTimeParseException e) { throw bad("必须提供 yyyy-MM-dd 格式的起止日期"); }
        if (!from.isBefore(to) || from.getYear()<2024 || to.isAfter(LocalDate.of(2026,1,1))) throw bad("超出两年数据范围");
        var dims = new ArrayList<>(v.dims);
        dims.add(v.date);
        var names = new LinkedHashMap<String,String>();
        var selected = new ArrayList<String>();
        var projected = new ArrayList<String>();
        var params = new LinkedHashMap<String,String>();
        params.put("dateFrom",from.toString()); params.put("dateTo",to.toString());
        params.put("view",v.name);
        if (explain) params.put("operation","explain");
        for (var field : fields) {
            String col = field.column;
            String fn = field.function;
            String key;
            String expr;
            if (fn.isEmpty()) {
                if (!dims.contains(col)) throw bad("非聚合列只能选择维度");
                projected.add(col);
                key = switch (col) {
                    case "bts_carrier_code" -> "carrierCode";
                    case "product_code" -> "productCode";
                    case "origin_airport_id" -> "originAirportId";
                    case "destination_airport_id" -> "destinationAirportId";
                    default -> "period";
                };
                expr = col.endsWith("_id") || key.equals("period") ? "CAST("+col+" AS CHAR)" : col;
            } else if (fn.equals("count") && col.equals("*")) {
                key="rowCount"; expr="COUNT(*)";
            } else if (fn.equals("distinct") && dims.contains(col)) {
                key="distinct_"+col; expr="COUNT(DISTINCT "+col+")";
            } else {
                if (!v.metrics.contains(col) || fn.equals("distinct") || fn.equals("count")) throw bad("指标与函数不匹配");
                params.put("aggregate",fn.toUpperCase(Locale.ROOT)); params.put("metric",col);
                String suffix = switch (col) {
                    case "premium_amount" -> "PremiumAmount";
                    case "payout_amount" -> "PayoutAmount";
                    default -> "_"+col;
                };
                key=fn+suffix;
                expr=fn+"("+col+")";
                if (!v.money() && fields.size()==groups.size()+1 && List.of("total","cancelled","delay_count").contains(col)) key="flightCount";
                if (fn.equals("avg")) expr="ROUND("+expr+",2)";
                if (col.endsWith("_amount")) expr="CAST("+expr+" AS CHAR)";
            }
            String alias=field.alias==null ? (fn.isEmpty()?col:key.toLowerCase(Locale.ROOT)) : field.alias;
            if (!alias.matches("[a-z_][a-z_0-9]{0,55}") || names.containsValue(key) || names.put(alias,key)!=null)
                throw bad("列或别名重复、无效");
            selected.add(expr+" AS "+key);
        }
        if (selected.size()==projected.size() || groups.size()!=projected.size() || !groups.containsAll(projected))
            throw bad("必须选择聚合指标，分组须与所选维度一致");
        var args = new ArrayList<Object>(List.of(from.toString(),to.toString()));
        String sql="SELECT "+String.join(",",selected)+" FROM "+v.name+" WHERE "+v.filter
                +" AND "+v.date+">=? AND "+v.date+"<?";
        for (var d : v.dims) {
            String value=filters.get(d+"=");
            if (value==null) continue;
            if (!value.matches(d.endsWith("_id")?"[0-9]{1,12}":"[A-Za-z0-9]{1,12}")) throw bad("维度值无效");
            sql+=" AND "+d+"=?";
            args.add(value.toUpperCase(Locale.ROOT)); params.put(d,value);
        }
        if (!groups.isEmpty()) sql+=" GROUP BY "+String.join(",",groups);
        if (sort!=null) {
            if (!names.containsKey(sort)) throw bad("排序请使用已选择的维度名或 AS 别名");
            sql+=" ORDER BY "+(names.get(sort).endsWith("Amount") ? "CAST("+names.get(sort)+" AS DECIMAL(38,2))" : names.get(sort))+(desc?" DESC":" ASC");
        } else if (!groups.isEmpty()) sql+=" ORDER BY "+String.join(",",groups);
        args.add(limit+1);
        var plan=new ReportSql.Plan((explain?"EXPLAIN ":"")+sql+" LIMIT ?",args,limit);
        return new AnalystSql(plan,params,List.of());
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
