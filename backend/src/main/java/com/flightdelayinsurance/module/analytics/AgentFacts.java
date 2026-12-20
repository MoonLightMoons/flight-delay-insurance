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
 * 服务端确定性事实：所有关键统计数值都由这里按固定模板生成，模型只负责定性解释。
 * 同时保留指标级核验作为兜底：回答里的比例数字必须与所声明指标（必要时叠加最近的分组）的真实取值一致，
 * 百分数只接受放大 100 后的写法，避免把 80% 写成 0.8%、也避免跨分组或跨指标互换后仍通过校验。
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

    /** 模型只做定性解释后的结果；dropped 表示原文含统计数字，相关句子已被剔除。 */
    record Narrative(String text, boolean dropped) {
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

    /** 服务端生成的结论：比例、班次、分钟与金额都按固定单位输出，可直接展示或作为回答主体。 */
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
                if (key.endsWith("Rate") || key.endsWith("Ratio") || key.endsWith("Share")) {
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
            if (metrics.isEmpty()) continue;
            String category = category(row);
            out.add((i == 0 ? prefix : "") + (category == null ? "" : category + "：") + String.join("，", metrics));
        }
        if (ReportSql.CASH.equals(String.valueOf(data.get("tool"))) && !out.isEmpty())
            out.replaceAll(line -> line + "（模拟资金流水）");
        return out;
    }

    /**
     * 模型回答只保留定性解释：含统计数字的分句一律剔除，数值一律由服务端事实给出，
     * 从源头消除百分比单位错误与跨分组取值互换的可能。
     */
    static Narrative qualitative(String answer) {
        if (answer == null || answer.isBlank()) return new Narrative("", false);
        StringBuilder text = new StringBuilder();
        boolean dropped = false;
        for (String sentence : answer.split("(?<=[。！？；;\n])")) {
            String clean = sentence.strip();
            if (clean.isEmpty()) continue;
            List<String> kept = new ArrayList<>();
            for (String clause : clean.split("(?<=[，,、])")) {
                String piece = clause.strip();
                if (piece.isEmpty()) continue;
                if (NUMBER.matcher(normalize(piece)).find()) {
                    dropped = true;
                    continue;
                }
                kept.add(piece);
            }
            if (kept.isEmpty()) continue;
            String merged = String.join("", kept).strip();
            if (merged.endsWith("，") || merged.endsWith("、") || merged.endsWith(","))
                merged = merged.substring(0, merged.length() - 1) + "。";
            text.append(merged);
        }
        String out = text.toString().strip();
        if (!out.isEmpty() && !out.matches(".*[。！？.!?]$")) out = out + "。";
        return new Narrative(out, dropped);
    }

    /**
     * 指标级核验（兜底）：回答中每个「比例指标 + 数字」都必须对应该指标的真实取值；
     * 数字就近绑定分组标签，跨分组或跨指标互换都会被拦下。
     */
    static boolean metricsMatch(String answer, List<Map<String, Object>> results) {
        if (answer == null || answer.isBlank() || results.isEmpty()) return true;
        Map<String, Map<String, Object>> rows = rowsByCategory(results);
        for (String sentence : normalize(answer).split("[。；;\n]")) {
            if (sentence.isBlank()) continue;
            List<Claim> claims = claims(sentence);
            if (claims.isEmpty()) continue;
            List<Mention> mentions = mentions(sentence, rows);
            List<Token> tokens = tokens(sentence);
            // 多指标并列时按出现顺序配对：“准点率 80%、延误率 20%”与“分别为 80% 和 20%”都适用。
            List<Token> listed = tokens.stream().filter(token -> token.start() >= claims.getLast().end()).toList();
            if (claims.size() > 1 && listed.size() >= claims.size()) {
                for (int i = 0; i < claims.size(); i++)
                    if (!accept(claims.get(i), listed.get(i), mentions, results)) return false;
                continue;
            }
            for (Claim claim : claims) {
                Token token = tokens.stream()
                        .filter(candidate -> candidate.start() >= claim.end()
                                && candidate.start() <= claim.end() + CLAIM_WINDOW)
                        .findFirst().orElse(null);
                if (token == null) continue;
                if (!accept(claim, token, mentions, results)) return false;
            }
        }
        return true;
    }

    /** 就近分组取值：同一句出现多个分组时，数字只与该指标最近的分组比对。 */
    private static boolean accept(Claim claim, Token token, List<Mention> mentions,
            List<Map<String, Object>> results) {
        String value = plain(token.text());
        Map<String, Object> row = nearest(claim.start(), mentions);
        if (row != null && row.get(claim.key()) instanceof Number number)
            return values(number.doubleValue(), token.percent()).contains(value);
        return metricValues(results, claim.key(), token.percent()).contains(value);
    }

    private static List<Token> tokens(String text) {
        List<Token> out = new ArrayList<>();
        Matcher matcher = NUMBER.matcher(text);
        while (matcher.find()) {
            boolean percent = matcher.end() < text.length() && text.charAt(matcher.end()) == '%';
            out.add(new Token(matcher.start(), matcher.group(), percent));
        }
        return out;
    }

    /** 数字在句中的位置与是否紧跟百分号：0.8% 不能再拿原始比例 0.8 过关。 */
    private record Token(int start, String text, boolean percent) {
    }

    private record Claim(int start, int end, String key) {
    }

    private record Mention(int start, int end, Map<String, Object> row) {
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
            out.add(new Claim(index, index + matched.length(), RATIO_KEYS.get(matched)));
            index += matched.length();
        }
        return out;
    }

    private static List<Mention> mentions(String sentence, Map<String, Map<String, Object>> rows) {
        List<Mention> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> entry : rows.entrySet()) {
            String label = entry.getKey();
            int from = 0;
            while (true) {
                int at = sentence.indexOf(label, from);
                if (at < 0) break;
                out.add(new Mention(at, at + label.length(), entry.getValue()));
                from = at + label.length();
            }
        }
        return out;
    }

    private static Map<String, Object> nearest(int position, List<Mention> mentions) {
        Map<String, Object> best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (Mention mention : mentions) {
            int distance = position >= mention.end() ? position - mention.end() : mention.start() - position;
            if (distance < bestDistance) {
                bestDistance = distance;
                best = mention.row();
            }
        }
        return best;
    }

    private static Set<String> metricValues(List<Map<String, Object>> results, String key, boolean percent) {
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, Object> result : results)
            for (Map<String, Object> row : rows(result))
                if (row.get(key) instanceof Number number) out.addAll(values(number.doubleValue(), percent));
        return out;
    }

    /** 百分数写法只接受放大 100 后的取值；不带百分号时同时接受原始比例写法。 */
    private static Set<String> values(double value, boolean percent) {
        Set<String> out = new LinkedHashSet<>();
        if (!percent) out.add(plain(BigDecimal.valueOf(value).toPlainString()));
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

    private static String plain(String token) {
        try {
            return new BigDecimal(token).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return token;
        }
    }
}
