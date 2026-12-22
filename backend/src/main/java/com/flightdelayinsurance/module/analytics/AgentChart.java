package com.flightdelayinsurance.module.analytics;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 图表规格由服务端从查询结果生成；模型只能建议类型，数值与分类键均以结果字段为准。 */
final class AgentChart {
    static final Set<String> TYPES = Set.of("AUTO", "BAR", "LINE", "PIE", "TABLE");
    private static final int MAX_SERIES = 30;
    private static final int MAX_SLICES = 8;

    private AgentChart() {
    }

    static String requested(String question, String preference, String suggested) {
        if (preference != null && !"AUTO".equals(preference)) return preference;
        if (question.contains("折线")) return "LINE";
        if (question.contains("饼图") || question.contains("饼状")) return "PIE";
        if (question.contains("柱状") || question.contains("条形")) return "BAR";
        if (question.contains("表格")) return "TABLE";
        if (question.contains("对比") && question.contains("图")) return "BAR";
        return TYPES.contains(suggested) ? suggested : "AUTO";
    }

    static String metric(String question, String tool, String hint) {
        if (ReportSql.CAUSES.equals(tool) && question.contains("占比")) return "causeShare";
        if (ReportSql.ON_TIME.equals(tool) && question.contains("准点率")) return "onTimeRate";
        if (ReportSql.DELAY.equals(tool) && question.contains("延误率")) return "delayRate";
        if (ReportSql.WEATHER.equals(tool)) return "severeWeatherDelayRate";
        return hint;
    }

    static ObjectNode build(String tool, List<Map<String, Object>> rows, List<Map<String, String>> columns,
            String preference, String categoryHint, String valueHint) {
        ObjectNode chart = AgentTools.JSON.createObjectNode();
        chart.put("tool", tool);
        chart.put("rowCount", rows.size());
        String wanted = preference == null || preference.isBlank() ? "AUTO" : preference.toUpperCase(Locale.ROOT);
        String category = category(tool, rows, categoryHint);
        String value = value(tool, rows, valueHint);
        List<Series> series = new ArrayList<>();
        if (category != null && value != null) {
            for (Map<String, Object> row : rows) {
                String label = label(row.get(category));
                Object raw = row.get(value);
                if (value.endsWith("Amount") && raw instanceof String amount) {
                    try {
                        raw = new java.math.BigDecimal(amount);
                    } catch (NumberFormatException invalid) {
                        continue;
                    }
                }
                Double parsed = number(raw);
                if (label == null || parsed == null) continue;
                series.add(new Series(label, parsed));
            }
        }
        if (ReportSql.SEARCH.equals(tool) || series.isEmpty() || !TYPES.contains(wanted)) {
            chart.put("type", "TABLE");
            return chart;
        }
        String type = type(tool, wanted, series);
        chart.put("type", type);
        chart.put("title", columnLabel(columns, value));
        if ("TABLE".equals(type)) {
            if (series.size() > MAX_SERIES) chart.put("note", "分组项超过 " + MAX_SERIES + " 个，已改为表格查看");
            return chart;
        }
        chart.put("categoryKey", category);
        chart.put("valueKey", value);
        chart.put("unit", unit(value));
        ArrayNode data = chart.putArray("series");
        for (Series item : series.subList(0, Math.min(series.size(), MAX_SERIES))) {
            ObjectNode node = data.addObject();
            node.put("label", item.label());
            node.put("value", item.value());
        }
        if (ReportSql.CASH.equals(tool) || AnalystSql.MONEY.equals(tool)) chart.put("note", "数据来源为模拟资金流水");
        else if ("weatherMinutes".equals(value)) chart.put("note", "按天气延误总分钟数降序，未按严重天气阈值过滤");
        else if (ReportSql.WEATHER.equals(tool)) chart.put("note", "仅统计天气延误严格超过阈值的航班");
        return chart;
    }

    private static String type(String tool, String preference, List<Series> series) {
        String natural = switch (tool) {
            case ReportSql.CASH -> "LINE";
            case ReportSql.CAUSES -> "PIE";
            default -> "BAR";
        };
        String chosen = "AUTO".equals(preference) ? natural : preference;
        if ("PIE".equals(chosen)
                && (series.size() > MAX_SLICES || series.stream().anyMatch(item -> item.value() < 0)))
            chosen = "BAR";
        if (("BAR".equals(chosen) || "LINE".equals(chosen)) && series.size() > MAX_SERIES) chosen = "TABLE";
        return chosen;
    }

    static String category(String tool, List<Map<String, Object>> rows, String hint) {
        String preferred = present(rows, hint);
        if (preferred != null) return preferred;
        return switch (tool) {
            case ReportSql.CAUSES -> present(rows, "causeType");
            case AnalystSql.MONEY, ReportSql.CASH -> present(rows, "productCode") != null ? "productCode" : present(rows, "period");
            case AnalystSql.NAME, ReportSql.ON_TIME -> present(rows, "carrierCode") != null
                    ? present(rows, "carrierCode") : present(rows, "period");
            default -> present(rows, "route");
        };
    }

    static String value(String tool, List<Map<String, Object>> rows, String hint) {
        if (ReportSql.WEATHER.equals(tool) && present(rows,"weatherMinutes") != null) return "weatherMinutes";
        if (ReportSql.CASH.equals(tool) && present(rows,"productCode") != null) return "cashPayoutRatio";
        if (AnalystSql.NAME.equals(tool)) return present(rows, "flightCount");
        if (AnalystSql.MONEY.equals(tool) && !rows.isEmpty())
            return rows.getFirst().keySet().stream().filter(k -> k.endsWith("Amount")).findFirst().orElse(null);
        String preferred = numeric(rows, hint);
        if (preferred != null) return preferred;
        return switch (tool) {
            case ReportSql.ON_TIME -> numeric(rows, "onTimeRate");
            case ReportSql.DELAY -> numeric(rows, "delayRate");
            case ReportSql.WEATHER -> numeric(rows, "severeWeatherDelayRate");
            case ReportSql.CASH -> numeric(rows, "cashPayoutRatio");
            case ReportSql.CAUSES -> numeric(rows, "causeMinutes");
            default -> null;
        };
    }

    private static String present(List<Map<String, Object>> rows, String key) {
        if (key == null || key.isBlank() || rows.isEmpty()) return null;
        return rows.getFirst().containsKey(key) ? key : null;
    }

    private static String numeric(List<Map<String, Object>> rows, String key) {
        String present = present(rows, key);
        return present != null && rows.stream().anyMatch(row -> number(row.get(present)) != null) ? present : null;
    }

    private static String label(Object value) {
        if (value == null) return null;
        if (value instanceof java.sql.Date date) return date.toLocalDate().toString();
        if (value instanceof java.time.LocalDate date) return date.toString();
        if (value instanceof String text) return text.isBlank() ? null : text;
        return null;
    }

    private static Double number(Object value) {
        if (value instanceof Number amount) {
            double parsed = amount.doubleValue();
            return Double.isFinite(parsed) ? parsed : null;
        }
        return null;
    }

    private static String unit(String key) {
        if (key.endsWith("Rate") || key.endsWith("Ratio") || key.endsWith("Share")) return "ratio";
        if (key.endsWith("Minutes")) return "minutes";
        if (key.endsWith("Amount")) return "CNY";
        return "";
    }

    private static String columnLabel(List<Map<String, String>> columns, String key) {
        for (Map<String, String> column : columns)
            if (key.equals(column.get("key"))) return column.get("label");
        return key;
    }

    private record Series(String label, double value) {
    }
}
