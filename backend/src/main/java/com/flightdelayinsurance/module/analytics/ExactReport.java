package com.flightdelayinsurance.module.analytics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 只在整句明确指定统计口径时执行。带筛选或比较的其他问题仍由 Agent 编排。 */
record ExactReport(AnalystSql query, String period, String metric) {
    private static final Pattern RANGE = Pattern.compile("(?:请统计)?(202[45])年(?:(0?[1-9]|1[012])月)?(.+)");
    static ExactReport match(String question) {
        var match = RANGE.matcher(question.replaceAll("[\\s，。、？?！!]","").replace("％","%"));
        if (!match.matches()) return null;
        String month = match.group(2);
        LocalDate date = LocalDate.of(Integer.parseInt(match.group(1)), month==null?1:Integer.parseInt(month),1);
        String from = date.toString();
        String to = (month==null ? date.plusYears(1) : date.plusMonths(1)).toString();
        String text = match.group(3);
        String period = match.group(1)+"年"+(month==null?"":month+"月");
        String sql;
        if (text.matches("(?:全部航司的?|BTS实际)?(?:一共|总共)?(?:有多少班航班|航班记录总数|总航班量|航班总数)(?:是多少)?(?:不要分组给出总数)?")) {
            sql = "SELECT SUM(total) FROM v_analytics_rollup WHERE flight_date >= '%s' AND flight_date < '%s'";
            return new ExactReport(parse(sql,from,to),period,"total");
        }
        if (text.matches("(?:三个产品合计的?|全部产品的?)?保费和赔付比(?:是多少)?")) {
            sql = "SELECT SUM(premium_amount), SUM(payout_amount) FROM v_analytics_settlement_product_daily WHERE settled_on >= '%s' AND settled_on < '%s'";
            return new ExactReport(parse(sql,from,to),period,"cash");
        }
        if (!text.matches("(?:有没有)?延误率(?:恰好|等于|超过|大于)100%的航线(?:一共)?(?:有多少条)?(?:有效样本至少1班)?")) return null;
        boolean over = text.contains("超过") || text.contains("大于");
        String view = "v_analytics_rollup_routes";
        sql = """
                SELECT COUNT(*) AS routeCount FROM (
                    SELECT origin_airport_id,destination_airport_id FROM v_analytics_rollup_routes
                    WHERE grain='D' AND flight_date>=? AND flight_date<?
                    GROUP BY origin_airport_id,destination_airport_id
                    HAVING SUM(eligible)>=1 AND SUM(delay_count)
                """ + (over ? ">" : "=") + " SUM(eligible)) AS routes";
        var plan = new ReportSql.Plan(sql,List.of(from,to),1);
        String condition = over ? "超过" : "等于";
        var params = Map.of("dateFrom",from,"dateTo",to,"view",view,"delayRate",condition+"100%","minEligible","1");
        return new ExactReport(new AnalystSql(plan,params,List.of()),period,condition);
    }

    private static AnalystSql parse(String sql,String from,String to) {
        return AnalystSql.parse(AgentTools.JSON.createObjectNode().put("sql",sql.formatted(from,to)));
    }

    String answer(Map<?,?> row) {
        if (metric.equals("total")) return row.get("flightCount")==null ? "该时段暂无汇总数据。" :
                period+" BTS 航班总数为 "+row.get("flightCount")+" 班，含取消与改降。";
        if (!metric.equals("cash")) return period+"到达延误率"+metric+" 100% 的航线有 "+row.get("routeCount")
                +" 条。按起降机场对统计，有效样本至少 1 班，小样本不宜直接推断未来风险。";
        if (row.get("sumPremiumAmount")==null) return "该时段暂无资金汇总数据。";
        BigDecimal premium = new BigDecimal(row.get("sumPremiumAmount").toString());
        BigDecimal payout = new BigDecimal(row.get("sumPayoutAmount").toString());
        String ratio = premium.signum()==0 ? "无法计算" :
                payout.movePointRight(2).divide(premium,2,RoundingMode.HALF_UP)+"%";
        return period+"模拟资金流水合计保费 "+premium+" 元，赔款 "+payout+" 元，现金赔付比 "+ratio+"。";
    }
}
