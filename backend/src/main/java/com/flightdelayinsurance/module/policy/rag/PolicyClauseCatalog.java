package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** 读取 docs/ai/clauses.json 中的审核条款与课程标准版参数。 */
public final class PolicyClauseCatalog {
    private static final ObjectMapper JSON = PolicyRagUtil.JSON;
    private static volatile PolicyClauseCatalog defaultInstance;

    public record ReviewProduct(String productCode, String productName, String termsVersion, String premiumAmount,
            String payoutAmount, String cancellationAmount, int delayThresholdMinutes, int cutoffMinutes,
            int coverageHours, String exclusionText) {
        /** 与原服务一致：清单字段与请求中的产品字段逐项严格相等才视为同一审核产品。 */
        public boolean matches(JsonNode input) {
            return input != null
                    && text(input, "productCode", productCode) && text(input, "productName", productName)
                    && text(input, "termsVersion", termsVersion) && text(input, "premiumAmount", premiumAmount)
                    && text(input, "payoutAmount", payoutAmount)
                    && text(input, "cancellationAmount", cancellationAmount)
                    && number(input, "delayThresholdMinutes", delayThresholdMinutes)
                    && number(input, "cutoffMinutes", cutoffMinutes)
                    && number(input, "coverageHours", coverageHours)
                    && text(input, "exclusionText", exclusionText);
        }

        public void writeTo(ObjectNode out) {
            out.put("productCode", productCode);
            out.put("productName", productName);
            out.put("termsVersion", termsVersion);
            out.put("premiumAmount", premiumAmount);
            out.put("payoutAmount", payoutAmount);
            out.put("cancellationAmount", cancellationAmount);
            out.put("delayThresholdMinutes", delayThresholdMinutes);
            out.put("cutoffMinutes", cutoffMinutes);
            out.put("coverageHours", coverageHours);
            out.put("exclusionText", exclusionText);
        }

        private static boolean text(JsonNode input, String field, String expected) {
            JsonNode value = input.get(field);
            return value != null && value.isTextual() && Objects.equals(expected, value.asText());
        }

        private static boolean number(JsonNode input, String field, int expected) {
            JsonNode value = input.get(field);
            return value != null && value.isNumber()
                    && value.decimalValue().compareTo(BigDecimal.valueOf(expected)) == 0;
        }
    }

    public record ClauseEntry(String id, String kind, String title, String version, String productCode,
            String article, String tags, String body, String url) {
    }

    private final List<ReviewProduct> review;
    private final List<ClauseEntry> entries;

    PolicyClauseCatalog(List<ReviewProduct> review, List<ClauseEntry> entries) {
        this.review = List.copyOf(review);
        this.entries = List.copyOf(entries);
    }

    public List<ReviewProduct> review() {
        return review;
    }

    public List<ClauseEntry> entries() {
        return entries;
    }

    /** 按来源范围筛选可检索片段：sim 仅模拟条款，public 仅公开资料，mixed 两者合并。 */
    public List<ClauseEntry> eligible(ReviewProduct product, String scope) {
        return entries.stream().filter(e -> "PUBLIC".equals(e.kind())
                ? !"sim".equals(scope)
                : !"public".equals(scope)
                        && Objects.equals(e.productCode(), product.productCode())
                        && Objects.equals(e.version(), product.termsVersion()))
                .toList();
    }

    public static PolicyClauseCatalog defaultCatalog() {
        PolicyClauseCatalog instance = defaultInstance;
        if (instance == null) {
            synchronized (PolicyClauseCatalog.class) {
                instance = defaultInstance;
                if (instance == null) {
                    Path path = resolveCatalogPath();
                    defaultInstance = instance = path == null ? loadPackaged() : load(path);
                }
            }
        }
        return instance;
    }

    public static PolicyClauseCatalog load(Path path) {
        try {
            return parse(JSON.readTree(Files.readString(path)));
        } catch (IOException e) {
            throw new PolicyRagException("无法读取条款清单 " + path);
        }
    }

    static PolicyClauseCatalog loadPackaged() {
        try (InputStream input = PolicyClauseCatalog.class.getResourceAsStream("/policy-rag/clauses.json")) {
            if (input == null) throw new PolicyRagException("未找到内置条款清单");
            return parse(JSON.readTree(input));
        } catch (IOException e) {
            throw new PolicyRagException("无法读取内置条款清单");
        }
    }

    static PolicyClauseCatalog parse(JsonNode root) {
        List<ReviewProduct> review = new ArrayList<>();
        for (JsonNode item : root.path("review")) {
            review.add(new ReviewProduct(text(item, "productCode"), text(item, "productName"),
                    text(item, "termsVersion"), text(item, "premiumAmount"), text(item, "payoutAmount"),
                    text(item, "cancellationAmount"), item.path("delayThresholdMinutes").asInt(),
                    item.path("cutoffMinutes").asInt(), item.path("coverageHours").asInt(),
                    text(item, "exclusionText")));
        }
        List<ClauseEntry> entries = new ArrayList<>();
        for (JsonNode item : root.path("entries")) {
            entries.add(new ClauseEntry(text(item, "id"), text(item, "kind"), text(item, "title"),
                    text(item, "version"), item.hasNonNull("productCode") ? item.get("productCode").asText() : null,
                    text(item, "article"), text(item, "tags"), text(item, "body"), text(item, "url")));
        }
        return new PolicyClauseCatalog(review, entries);
    }

    private static String text(JsonNode item, String field) {
        JsonNode value = item.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    /** 后端工作目录随启动方式变化：仓库根目录、backend/ 或测试目录均可定位清单。 */
    static Path resolveCatalogPath() {
        String override = System.getProperty("policy.clauses.path");
        if (override == null || override.isBlank()) override = System.getenv("POLICY_CLAUSES_PATH");
        if (override != null && !override.isBlank()) return Path.of(override);
        for (Path candidate : List.of(Path.of("docs/ai/clauses.json"), Path.of("../docs/ai/clauses.json"),
                Path.of("../../docs/ai/clauses.json"))) {
            if (Files.isRegularFile(candidate)) return candidate;
        }
        return null;
    }
}
