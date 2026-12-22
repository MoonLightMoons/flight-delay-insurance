package com.flightdelayinsurance.module.analytics;

import com.flightdelayinsurance.common.exception.BusinessException;
import org.springframework.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 受控统计查询的唯一执行入口：固定模板、只读从库、统一列定义与告警。 */
@Service
@Profile("business")
public class AnalyticsQueries {
    static final Map<String, String> ROUTES = Map.of("on-time-rates", ReportSql.ON_TIME,
            "route-risk", ReportSql.RISK, "route-delay-rates", ReportSql.DELAY,
            "delay-causes", ReportSql.CAUSES, "severe-weather-routes", ReportSql.WEATHER,
            "settlement-ratios", ReportSql.CASH);
    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("flightCount", "航班架次"), Map.entry("maxPayoutAmount", "单日最高赔款"), Map.entry("maxPremiumAmount", "单日最高保费"),
            Map.entry("minPayoutAmount", "单日最低赔款"), Map.entry("minPremiumAmount", "单日最低保费"),
            Map.entry("avgPayoutAmount", "有记录日期的日均赔款"), Map.entry("avgPremiumAmount", "有记录日期的日均保费"),
            Map.entry("sumPayoutAmount", "累计赔款"), Map.entry("sumPremiumAmount", "累计保费"),
            Map.entry("productCode", "产品代码"), Map.entry("weatherMinutes", "天气延误总分钟数"),
            Map.entry("route", "航线"), Map.entry("totalFlights", "航班总数"),
            Map.entry("eligibleFlights", "有效样本"), Map.entry("delayRate", "到达延误率"),
            Map.entry("onTimeRate", "准点率"), Map.entry("cancellationRate", "取消率"),
            Map.entry("averageArrivalDelayMinutes", "平均晚到分钟数"), Map.entry("premiumAmount", "保费"),
            Map.entry("payoutAmount", "赔款"), Map.entry("cashPayoutRatio", "现金赔付比"),
            Map.entry("causeMinutes", "归因时长"), Map.entry("causeShare", "归因占比"),
            Map.entry("severeWeatherDelayRate", "严重天气延误占比"));
    private static final Logger audit = LoggerFactory.getLogger("analytics.audit");

    private final ReplicaReader reader;
    private final ReportCache cache=new ReportCache();
    private final ReportMetrics metrics=new ReportMetrics();

    Map<String,Object> monitoring() {
        return Map.of("replica",reader.status(useRollup),"reports",metrics.snapshot(),"cacheHits",cache.hits(),"rollup",useRollup);
    }
    private ReplicaReader.Data read(String tool,ReportSql.Plan plan) {
        long started=System.nanoTime();
        boolean failed=true;
        try {
            var data=reader.execute(plan);
            failed=false;
            return data;
        } finally {
            metrics.record(tool,(System.nanoTime()-started)/1_000_000,failed);
        }
    }
    @org.springframework.beans.factory.annotation.Value("${analytics.rollup:false}")
    private boolean useRollup;

    public AnalyticsQueries(ReplicaReader reader) {
        this.reader = reader;
    }

    public boolean configured() {
        return reader.configured();
    }

    /** 报表路径到工具名的映射；未知路径返回 null。 */
    public static String tool(String report) {
        return ROUTES.get(report);
    }

    ReportSql.Plan plan(String tool, Map<String, String> parameters) {
        return new ReportSql(parameters).plan(tool,useRollup,false);
    }

    Map<String, Object> execute(String tool, Map<String, String> q) {
        return execute(tool,q,false);
    }

    Map<String,Object> execute(String tool, Map<String,String> q, boolean interactive) {
        ReportSql.Plan plan = new ReportSql(q).plan(tool,useRollup,interactive);
        return executePlan(tool, q, plan);
    }

    Map<String,Object> analyst(AnalystSql query) {
        var params = query.parameters();
        if (params.containsKey("operation")) {
            var rows = query.metadata();
            if (query.plan() != null) {
                ReplicaReader.Data plan;
                try {
                    plan = read(AnalystSql.NAME, query.plan());
                } catch (BusinessException ex) {
                    if (ex.getStatus()!=HttpStatus.FORBIDDEN) throw ex;
                    return Map.of("tool", AnalystSql.NAME, "parameters", params, "rows", List.of(),
                            "rowCount", 0, "truncated", false, "columns", List.of(),
                            "warnings", List.of(ex.getMessage()+"。如需统计可继续执行普通 SELECT。"));
                }
                rows = plan.rows().stream().map(row -> {
                    Map<String,Object> access = new LinkedHashMap<>();
                    for (String key : List.of("type","rows","filtered","key","Extra"))
                        access.put(key,row.get(key));
                    return access;
                }).toList();
            }
            return Map.of("tool", AnalystSql.NAME, "parameters", params, "rows", rows,
                    "rowCount", rows.size(), "truncated", false, "warnings", List.of(), "columns", rows.isEmpty() ? List.of() : columns(rows));
        }
        boolean money = "v_analytics_settlement_product_daily".equals(params.get("view"));
        return executePlan(money ? AnalystSql.MONEY : AnalystSql.NAME, params, query.plan());
    }

    private static String flightLabel(Map<String,String> parameters) {
        String aggregation = switch (parameters.get("aggregate")) {
            case "MAX" -> "单日最高";
            case "MIN" -> "单日最低";
            case "AVG" -> "有记录日期的日均";
            default -> "累计";
        };
        String metric = switch (parameters.get("metric")) {
            case "cancelled" -> "取消班次";
            case "delay_count" -> "延误班次";
            default -> "航班量";
        };
        return aggregation + metric;
    }

    private Map<String, Object> executePlan(String tool, Map<String, String> q, ReportSql.Plan plan) {
        String queryId = UUID.randomUUID().toString();
        long start = System.nanoTime();
        boolean cached=useRollup && !AnalystSql.MONEY.equals(tool) && RollupSql.supports(tool,q);
        var raw = cached ? cache.get(plan,()->read(tool,plan)) : read(tool,plan);
        var result = new LinkedHashMap<String, Object>();
        var warnings = new LinkedHashSet<String>();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var row:raw.rows()) rows.add(new LinkedHashMap<>(row));
        if (ReportSql.CAUSES.equals(tool) && !rows.isEmpty()) {
            rows = causes(rows.getFirst(), result);
            if (((Number) result.get("causeKnownFlights")).longValue() < 30) warnings.add("完整归因样本少于 30 班");
        }
        boolean truncated = rows.size() > plan.limit();
        if (truncated) rows = rows.subList(0, plan.limit());
        for (var row : rows) {
            if (row.get("lowSample") instanceof Number n) row.put("lowSample", n.intValue() != 0);
            if (Boolean.TRUE.equals(row.get("lowSample"))) warnings.add("有效样本少于 30 班");
            if (row.get("weatherUnknownFlights") instanceof Number n && n.longValue() > 0)
                warnings.add("部分延误班次缺少天气归因");
        }
        if (rows.isEmpty()) warnings.add("该范围没有匹配记录");
        if (truncated) warnings.add("按返回上限截取");
        result.put("queryId", queryId);
        result.put("tool", tool);
        result.put("parameters", q);
        result.put("dataSource", ReportSql.CASH.equals(tool) || AnalystSql.MONEY.equals(tool) ? "SIMULATED" : "BTS");
        result.put("metricVersion", "v1");
        result.put("dataAsOf", raw.asOf());
        result.put("rowCount", rows.size());
        result.put("truncated", truncated);
        result.put("rows", rows);
        result.put("warnings", warnings);
        List<Map<String,String>> fields = rows.isEmpty() ? List.of() : columns(rows);
        if (AnalystSql.NAME.equals(tool)) {
            for (var field : fields) if ("flightCount".equals(field.get("key"))) {
                field.put("label", flightLabel(q));
                field.put("unit", "班");
            }
        }
        result.put("columns", fields);
        audit.info("分析请求 {} {} 区间 {} 到 {} 从库 {} 行 {} ms", queryId, tool, q.get("dateFrom"),
                q.get("dateTo"), rows.size(), (System.nanoTime() - start) / 1000000);
        return result;
    }

    static BigDecimal ratio(long x, long y) {
        return y == 0 ? null : BigDecimal.valueOf(x).divide(BigDecimal.valueOf(y), 4, RoundingMode.HALF_UP);
    }

    static List<Map<String, Object>> causes(Map<String, Object> row, Map<String, Object> result) {
        long total = ReportSql.CAUSE_TYPES.stream().mapToLong(key -> ((Number) row.get(key)).longValue()).sum();
        long delayed = ((Number) row.get("delayedFlights")).longValue();
        long known = ((Number) row.get("causeKnownFlights")).longValue();
        result.put("delayedFlights", delayed);
        result.put("causeKnownFlights", known);
        result.put("causeCoverageRate", ratio(known, delayed));
        result.put("totalCauseMinutes", total);
        var data = new ArrayList<Map<String, Object>>();
        for (String type : ReportSql.CAUSE_TYPES) {
            var item = new LinkedHashMap<String, Object>();
            long n = ((Number) row.get(type)).longValue();
            item.put("causeType", type);
            item.put("causeMinutes", n);
            item.put("causeShare", ratio(n, total));
            data.add(item);
        }
        return data;
    }

    static List<Map<String, String>> columns(List<Map<String, Object>> rows) {
        return rows.getFirst().keySet().stream().map(key -> {
            String unit = key.endsWith("Minutes") ? "分钟" : key.endsWith("Amount") ? "元"
                    : key.endsWith("Flights") ? "班"
                    : key.endsWith("Rate") || key.endsWith("Ratio") || key.endsWith("Share") ? "比例" : "";
            String type = key.equals("lowSample") ? "boolean" : key.endsWith("Amount") ? "decimalString"
                    : !unit.isEmpty() || key.endsWith("Count") ? "number" : "string";
            Map<String, String> column = new LinkedHashMap<>();
            column.put("key", key);
            column.put("label", LABELS.getOrDefault(key, key));
            column.put("type", type);
            column.put("unit", unit);
            return column;
        }).toList();
    }
}
