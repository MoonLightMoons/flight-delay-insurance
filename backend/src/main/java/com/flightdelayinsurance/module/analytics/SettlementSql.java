package com.flightdelayinsurance.module.analytics;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static com.flightdelayinsurance.common.Inputs.bad;

/** 只接受一个分组和一个聚合的 SELECT 子集。原始文本永不传给 JDBC。 */
record SettlementSql(ReportSql.Plan plan, Map<String, String> parameters) {
    static final String NAME = "execute_sql";
    static final String FORMAT = "按产品统计每日模拟资金的极值、平均或总额。仅支持如下 SQL，"
            + "MAX 可换 MIN、AVG、SUM，payout_amount 可换 premium_amount。仅统计有记录的日期，自动限定 CNY。"
            + "SELECT product_code, MAX(payout_amount) FROM v_analytics_settlement_product_daily "
            + "WHERE settled_on >= '2025-12-01' AND settled_on < '2026-01-01' GROUP BY product_code";
    private static final Pattern GRAMMAR = Pattern.compile(
            "SELECT product_code *, *(MAX|MIN|AVG|SUM) *\\( *(payout_amount|premium_amount) *\\) "
            + "FROM v_analytics_settlement_product_daily WHERE settled_on *>= *'(\\d{4}-\\d{2}-\\d{2})' "
            + "AND settled_on *< *'(\\d{4}-\\d{2}-\\d{2})' GROUP BY product_code", Pattern.CASE_INSENSITIVE);

    static SettlementSql parse(JsonNode args) {
        if (args == null) throw bad(FORMAT);
        String sql = args.path("sql").asText("");
        if (args.size() != 1 || sql.length() > 512) throw bad(FORMAT);
        var match = GRAMMAR.matcher(sql.strip().replaceAll("\\s+", " "));
        if (!match.matches()) throw bad(FORMAT);
        try {
            var start = LocalDate.parse(match.group(3));
            var end = LocalDate.parse(match.group(4));
            if (!start.isBefore(end) || start.getYear() < 2024 || end.isAfter(LocalDate.of(2026, 1, 1)))
                throw bad("区间应在 [2024-01-01, 2026-01-01) 内");
            String fn = match.group(1).toUpperCase(Locale.ROOT);
            boolean payout = "payout_amount".equalsIgnoreCase(match.group(2));
            String field = payout ? "payout_amount" : "premium_amount";
            String alias = fn.toLowerCase(Locale.ROOT) + (payout ? "PayoutAmount" : "PremiumAmount");
            var plan = new ReportSql.Plan("SELECT product_code productCode, CAST(ROUND(" + fn + "("
                    + field + "),2) AS CHAR) " + alias + " FROM v_analytics_settlement_product_daily "
                    + "WHERE settled_on>=? AND settled_on<? AND currency=? GROUP BY product_code "
                    + "ORDER BY product_code LIMIT ?", List.of(start.toString(), end.toString(), "CNY", 101), 100);
            return new SettlementSql(plan, Map.of("dateFrom", start.toString(), "dateTo", end.toString(),
                    "metric", field, "aggregate", fn));
        } catch (DateTimeParseException invalid) {
            throw bad("请检查统计日期");
        }
    }
}
