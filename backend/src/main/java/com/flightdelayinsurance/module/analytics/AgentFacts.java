package com.flightdelayinsurance.module.analytics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 服务端确定性事实：把结构化查询结果整理成「分组 + 指标 + 数值」的结论，并据此对模型回答做指标级核验。
 * 模型只负责解释，比例数字必须与所声明指标（必要时叠加所提到的分组）的真实取值一致，
 * 避免把准点率与延误率互换后仍通过校验。
 */
final class AgentFacts {
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final int CLAIM_WINDOW = 14;
    /** 比例指标标签，按长度从长到短匹配，避免“占比”抢走“严重天气延误占比”。 */
    private static final List<String> RATIO_LABELS = List.of("严重天气延误占比", "完整归因覆盖率", "现金赔付比",
            "到达延误率", "归因占比", "准点率", "取消率", "赔付比", "延误率", "占比");
    private static final Map<String, String> RATIO_KEYS = Map.of(
            "严重天气延误占比", "severeWeatherDelayRate", "完整归因覆盖率", "causeCoverageRate",
            "现金赔付比", "cashPayoutRatio", "到达延误率", "delayRate", "归因占比", "causeShare",
            "准点率", "onTimeRate", "取消率", "cancellationRate", "赔付比", "cashPayoutRatio",
            "延误率", "delayRate", "占比", "causeShare");
    private static final List<String> CATEGORY_KEYS = List.of("carrierCode", "route", "period", "groupKey",
            "causeType", "flightNumber", "date", "airline");
    private static final List<String> COUNT_KEYS = List.of("eligibleFlights", "totalFlights", "delayedFlights");

    private AgentFacts() {
    }

    /** 去掉千分位与全角百分号，“1,234 班”“42.1％”应参与同一套核验。 */
    static String normalize(String text) {
        if (text == null) return "";
        return text.replace('\uFF05', '%').replaceAll("(?<=\\d),(?=\\d)", "");
    }

    /** 只有实际返回行的结果才能支撑统计结论。 */
    static boolean hasRows(Map<String, Object> data) {
        return data.get("rowCount") instanceof Number number && number.intValue() > 0;
    }

    /** 服务端生成的结论：只包含查询结果里真实存在的指标，可直接展示或作为回退答案。 */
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
                if (!(entry.getValue() instanceof Number number)) continue;
                String key = entry.getKey();
                double value = number.doubleValue();
                if (!Double.isFinite(value)) continue;
                if (key.endsWith("Rate") || key.endsWith("Ratio") || key.endsWith("Share"))
                    metrics.add(name(labels, key) + " " + percent(value));
                else if (COUNT_KEYS.contains(key)) metrics.add(name(labels, key) + " " + count(number.longValue()) + " 班");
            }
            if (metrics.isEmpty()) continue;
            String category = category(row);
            out.add((i == 0 ? prefix : "") + (category == null ? "" : category + "：") + String.join("，", metrics));
        }
        if (ReportSql.CASH.equals(String.valueOf(data.get("tool"))) && !out.isEmpty())
            out.replaceAll(line -> line + "（模拟资金流水）");
        return out;
    }

    /**
     * 指标级核验：回答中每个「比例指标 + 数字」都必须对应该指标的真实取值；
     * 句子里唯一出现的分组标签会把校验范围收窄到该行，防止跨分组张冠李戴。
     */
    static boolean metricsMatch(String answer, List<Map<String, Object>> results) {
        if (answer == null || answer.isBlank() || results.isEmpty()) return true;
        Map<String, Map<String, Object>> rows = rowsByCategory(results);
        for (String sentence : normalize(answer).split("[。；;\n]")) {
            if (sentence.isBlank()) continue;
            Set<String> mentioned = new LinkedHashSet<>();
            for (String label : rows.keySet()) if (sentence.contains(label)) mentioned.add(label);
            Map<String, Object> row = mentioned.size() == 1 ? rows.get(mentioned.iterator().next()) : null;
            List<Claim> claims = claims(sentence);
            if (claims.isEmpty()) continue;
            // 多指标并列时按出现顺序配对：“准点率 80%、延误率 20%”与“分别为 80% 和 20%”都适用。
            List<String> listed = numbers(sentence.substring(claims.getFirst().end()));
            if (claims.size() > 1 && listed.size() >= claims.size()) {
                for (int i = 0; i < claims.size(); i++)
                    if (!accept(claims.get(i).key(), listed.get(i), row, results)) return false;
                continue;
            }
            for (Claim claim : claims) {
                int from = claim.end();
                Matcher matcher = NUMBER.matcher(sentence.substring(from, Math.min(sentence.length(), from + CLAIM_WINDOW)));
                if (!matcher.find()) continue;
                if (!accept(claim.key(), matcher.group(), row, results)) return false;
            }
        }
        return true;
    }

    /** 句子里出现过唯一分组时按该行取值校验，否则退到该指标在全部结果中的取值集合。 */
    private static boolean accept(String key, String token, Map<String, Object> row,
            List<Map<String, Object>> results) {
        String value = plain(token);
        if (row != null && row.get(key) instanceof Number number) return values(number.doubleValue()).contains(value);
        return metricValues(results, key).contains(value);
    }

    private static List<String> numbers(String text) {
        List<String> out = new ArrayList<>();
        Matcher matcher = NUMBER.matcher(text);
        while (matcher.find()) out.add(matcher.group());
        return out;
    }

    private record Claim(int end, String key) {
    }

    private static List<Claim> claims(String sentence) {
        List<Claim> out = new ArrayList<>();
        int index = 0;
        while (index < sentence.length()) {
            String matched = null;
            for (String label : RATIO_LABELS) if (sentence.startsWith(label, index)) {
                matched = label;
                break;
            }
            if (matched == null) {
                index++;
                continue;
            }
            out.add(new Claim(index + matched.length(), RATIO_KEYS.get(matched)));
            index += matched.length();
        }
        return out;
    }

    private static Set<String> metricValues(List<Map<String, Object>> results, String key) {
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, Object> result : results)
            for (Map<String, Object> row : rows(result))
                if (row.get(key) instanceof Number number) out.addAll(values(number.doubleValue()));
        return out;
    }

    /** 允许 0 至 2 位小数的百分数写法，以及原始比例写法。 */
    private static Set<String> values(double value) {
        Set<String> out = new LinkedHashSet<>();
        out.add(plain(BigDecimal.valueOf(value).toPlainString()));
        BigDecimal scaled = BigDecimal.valueOf(value * 100);
        for (int scale = 0; scale <= 2; scale++)
            out.add(plain(scaled.setScale(scale, RoundingMode.HALF_UP).toPlainString()));
        return out;
    }

    private static Map<String, Map<String, Object>> rowsByCategory(List<Map<String, Object>> results) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> result : results) {
            for (Map<String, Object> row : rows(result)) {
                for (String key : CATEGORY_KEYS) {
                    if (row.get(key) instanceof String text && !text.isBlank() && text.length() <= 20)
                        out.putIfAbsent(text, row);
                }
            }
        }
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

    private static String percent(double value) {
        return BigDecimal.valueOf(value * 100).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros()
                .toPlainString() + "%";
    }

    private static String count(long value) {
        return new DecimalFormat("#,##0").format(value);
    }

    private static String plain(String token) {
        try {
            return new BigDecimal(token).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return token;
        }
    }
}
