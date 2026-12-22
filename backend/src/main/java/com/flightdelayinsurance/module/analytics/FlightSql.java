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
record FlightSql(ReportSql.Plan plan, Map<String, String> parameters) {
    static final String NAME = "flight_sql";
    static final String FORMAT = "按航司统计有记录日期的单日航班量、取消量或延误量。仅限如下语法，"
            + "MAX 可换 AVG、MIN、SUM，cancelled 可换 total 或 delay_count。系统自动限定航司日粒度。"
            + "SELECT bts_carrier_code, MAX(cancelled) FROM v_analytics_rollup "
            + "WHERE flight_date >= '2025-12-01' AND flight_date < '2026-01-01' GROUP BY bts_carrier_code";
    private static final Pattern GRAMMAR = Pattern.compile(
            "SELECT bts_carrier_code *, *(MAX|MIN|AVG|SUM) *\\( *(total|cancelled|delay_count) *\\) "
            + "FROM v_analytics_rollup WHERE flight_date *>= *'(\\d{4}-\\d{2}-\\d{2})' "
            + "AND flight_date *< *'(\\d{4}-\\d{2}-\\d{2})' GROUP BY bts_carrier_code", Pattern.CASE_INSENSITIVE);

    static FlightSql parse(JsonNode args) {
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
            String field = match.group(2).toLowerCase(Locale.ROOT);
            var plan = new ReportSql.Plan("SELECT bts_carrier_code carrierCode, ROUND(" + fn + "(" + field
                    + "),2) flightCount FROM v_analytics_rollup WHERE grain='C' AND flight_date>=? AND flight_date<? "
                    + "GROUP BY bts_carrier_code ORDER BY flightCount DESC, carrierCode LIMIT ?",
                    List.of(start.toString(), end.toString(), 101), 100);
            return new FlightSql(plan, Map.of("dateFrom", start.toString(), "dateTo", end.toString(),
                    "metric", field, "aggregate", fn));
        } catch (DateTimeParseException invalid) {
            throw bad("请检查统计日期");
        }
    }
}
