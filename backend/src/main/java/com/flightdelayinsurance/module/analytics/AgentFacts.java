package com.flightdelayinsurance.module.analytics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 服务端确定性事实：关键统计数值由这里按固定模板生成，与模型输出相互独立。
 * 数据库负责可信数据、后端负责确定性计算、模型负责理解与解释，三者互不替代。
 */
final class AgentFacts {
    /** 比例、计数、分钟与金额都按固定单位输出，避免前端或模型各自换算。 */
    private static final List<String> CATEGORY_KEYS = List.of("carrierCode", "route", "productCode", "period", "groupKey",
            "causeType", "flightNumber", "date", "airline");
    private static final List<String> COUNT_KEYS = List.of("eligibleFlights", "totalFlights", "delayedFlights");

    private static final java.util.regex.Pattern AMOUNT = java.util.regex.Pattern.compile(
            "([0-9]+(?:[.][0-9]+)?)\\s*(万|亿)?元");

    /** 金额只能来自已返回的模拟资金结果或本轮核实的条款。 */
    static boolean amountsSupported(String answer,List<Map<String,Object>> results,
                                    com.fasterxml.jackson.databind.JsonNode citations) {
        var verified = new java.util.HashSet<BigDecimal>();
        for (var data:results) {
            if (!"SIMULATED".equals(data.get("dataSource"))) continue;
            for (var row:rows(data)) for (var entry:row.entrySet()) {
                String name=entry.getKey().toLowerCase(java.util.Locale.ROOT);
                if (name.contains("count") || name.contains("ratio") || name.endsWith("rate")) continue;
                if (!(name.contains("amount") || name.contains("premium") || name.contains("payout")
                        || name.contains("income") || name.contains("revenue"))) continue;
                try { verified.add(new BigDecimal(String.valueOf(entry.getValue())).stripTrailingZeros()); }
                catch (NumberFormatException ignored) { }
            }
        }
        for (var item:citations) {
            var matches=AMOUNT.matcher(item.path("body").asText());
            while (matches.find()) verified.add(amount(matches));
        }
        var matches=AMOUNT.matcher(answer.replace(",",""));
        while (matches.find()) if (!verified.contains(amount(matches))) return false;
        return true;
    }

    private static BigDecimal amount(java.util.regex.Matcher m) {
        return new BigDecimal(m.group(1)).movePointRight(m.group(2)==null?0:"万".equals(m.group(2))?4:8)
                .stripTrailingZeros();
    }

    private AgentFacts() {
    }

    /** 只有实际返回行的结果才能支撑统计结论。 */
    static boolean hasRows(Map<String, Object> data) {
        return data.get("rowCount") instanceof Number number && number.intValue() > 0;
    }

    /** 服务端生成的结论：比例、班次、分钟与金额都按固定单位输出，可直接展示。 */
    static List<String> conclusions(List<Map<String, Object>> results, int maxRows) {
        if (results.isEmpty()) return List.of();
        Map<String, Object> data = results.getLast();
        List<Map<String, Object>> rows = rows(data);
        if (rows.isEmpty()) return List.of();
        Map<String, String> parameters = parameters(data);
        Map<String, String> labels = labels(data);
        String prefix = parameters.get("dateFrom") != null && parameters.get("dateTo") != null
                ? parameters.get("dateFrom") + " 至 " + parameters.get("dateTo") + "，" : "";
        List<String> out = new ArrayList<>();
        for (int i = 0; i < Math.min(rows.size(), maxRows); i++) {
            Map<String, Object> row = rows.get(i);
            List<String> metrics = new ArrayList<>();
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                String key = entry.getKey();
                String label = name(labels, key);
                if ("flightCount".equals(key)) {
                    metrics.add(label + " " + entry.getValue() + " 班");
                } else if (key.endsWith("Rate") || key.endsWith("Ratio") || key.endsWith("Share")) {
                    Double ratio = decimal(entry.getValue());
                    if (ratio != null) metrics.add(label + " " + percent(ratio));
                } else if (COUNT_KEYS.contains(key)) {
                    if (entry.getValue() instanceof Number number)
                        metrics.add(label + " " + count(number.longValue()) + " 班");
                } else if (key.endsWith("Minutes")) {
                    Double minutes = decimal(entry.getValue());
                    if (minutes != null) metrics.add(label + " " + decimalText(minutes) + " 分钟");
                } else if (key.endsWith("Amount")) {
                    Double amount = decimal(entry.getValue());
                    if (amount != null) metrics.add(label + " " + money(amount));
                }
            }
            if (metrics.isEmpty() && (AnalystSql.NAME.equals(data.get("tool")) || AnalystSql.MONEY.equals(data.get("tool"))))
                row.forEach((key,value)-> { if (value!=null) metrics.add(key+" "+value); });
            if (metrics.isEmpty()) continue;
            String category = category(row);
            out.add((i == 0 ? prefix : "") + (category == null ? "" : category + "：") + String.join("，", metrics));
        }
        if ((ReportSql.CASH.equals(data.get("tool")) || AnalystSql.MONEY.equals(data.get("tool"))) && !out.isEmpty())
            out.replaceAll(line -> line + "（模拟资金流水）");
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> data) {
        Object rows = data.get("rows");
        return rows instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> parameters(Map<String, Object> data) {
        Object parameters = data.get("parameters");
        return parameters instanceof Map<?, ?> map ? (Map<String, String>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> labels(Map<String, Object> data) {
        if (!(data.get("columns") instanceof List<?> columns)) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        for (Object item : columns) {
            if (!(item instanceof Map<?, ?> column)) continue;
            Object key = column.get("key");
            Object label = column.get("label");
            if (key != null && label != null) out.put(String.valueOf(key), String.valueOf(label));
        }
        return out;
    }

    private static String name(Map<String, String> labels, String key) {
        return labels.getOrDefault(key, key);
    }

    private static String category(Map<String, Object> row) {
        for (String key : CATEGORY_KEYS) {
            Object value = row.get(key);
            if (value instanceof String text && !text.isBlank()) return text;
        }
        return null;
    }

    /** 金额在从库里可能是数值也可能是 DECIMAL 字符串，统一按 double 归一后格式化。 */
    private static Double decimal(Object value) {
        double parsed;
        if (value instanceof Number number) parsed = number.doubleValue();
        else if (value instanceof String text) {
            try {
                parsed = new BigDecimal(text.strip()).doubleValue();
            } catch (NumberFormatException e) {
                return null;
            }
        } else return null;
        return Double.isFinite(parsed) ? parsed : null;
    }

    private static String percent(double value) {
        return BigDecimal.valueOf(value * 100).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros()
                .toPlainString() + "%";
    }

    private static String decimalText(double value) {
        return BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros()
                .toPlainString();
    }

    private static String count(long value) {
        return new DecimalFormat("#,##0").format(value);
    }

    private static String money(double value) {
        return new DecimalFormat("#,##0.00").format(value) + " 元";
    }
}
