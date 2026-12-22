package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 航延险条款问答：产品快照匹配、规则试算与独立业务记录。 */
public class PolicyAnswerService {
    private static final ObjectMapper JSON = PolicyRagUtil.JSON;
    private static final String NO_EVIDENCE_ANSWER = "当前资料不足以回答这个问题，请核对产品版本或联系人工。";
    private static final DateTimeFormatter SHANGHAI_TIME = DateTimeFormatter.ofPattern("yyyy/M/d HH:mm:ss",
            Locale.CHINA);

    private final PolicyClauseCatalog catalog;
    private final PolicyRagSettings settings;
    private final PolicySearch search;
    PolicyAnswerService(PolicyClauseCatalog catalog, PolicyRagSettings settings, PolicySearch search) {
        this.catalog=catalog;
        this.settings=settings;
        this.search=search;
    }

    public ObjectNode answer(JsonNode input) {
        return answer(input,List.of(),null,null);
    }

    ObjectNode answer(JsonNode input,List<String> history,java.util.function.Consumer<Object> send,
                      com.flightdelayinsurance.module.analytics.AnalyticsQueries queries) {
        ObjectNode in=normalizeInput(input);
        var product=matchReview(in);
        if (product==null || !settings.chatConfigured()) return noEvidence();
        var agent=new PolicyAgent(in,product,catalog,new KnowledgeSession(catalog,settings,search),queries,send==null?ignored->{}:send);
        return agent.run(history, messages -> OpenAiPolicyGenerator.complete(settings,messages,agent.tools.definitions(),send));
    }

    static String claimAnswer(JsonNode claim) {
        String amount = claim.path("amount").asText("");
        return switch (claim.path("claimStatus").asText("")) {
            case "PAID" -> !amount.isBlank() && amount.equals(claim.path("credited").asText())
                    ? "本保单已赔付 " + amount + " 元，已核对钱包入账流水。"
                    : "理赔状态为已赔付，入账流水尚未核实，请联系人工核对。";
            case "APPROVED" -> "本保单理赔已核准 " + amount + " 元，尚未确认到账。";
            case "REJECTED" -> "本保单理赔已拒赔，赔付金额为 0.00 元。";
            case "PENDING" -> "本保单理赔处理中，尚未确认赔付金额。";
            default -> null;
        };
    }

    /** 规则返回的试算结果，与页面试算文字使用同一份数值。 */
    public static ObjectNode trialFor(int minutes, PolicyClauseCatalog.ReviewProduct product) {
        boolean pay = minutes >= product.delayThresholdMinutes();
        ObjectNode trial = JSON.createObjectNode();
        trial.put("arrivalDelayMinutes", minutes);
        trial.put("direction", pay ? "PAY" : "NO_PAY");
        trial.put("payoutAmount", pay ? product.payoutAmount() : "0.00");
        return trial;
    }

    private ObjectNode normalizeInput(JsonNode input) {
        ObjectNode in = input != null && input.isObject() ? (ObjectNode) input : JSON.createObjectNode();
        if (in.path("preview").isBoolean() && in.path("preview").booleanValue()) {
            PolicyClauseCatalog.ReviewProduct std = catalog.review().stream()
                    .filter(r -> "STD".equals(r.productCode()) && "1.0".equals(r.termsVersion()))
                    .findFirst().orElse(null);
            if (std == null) return JSON.createObjectNode();
            ObjectNode effective = JSON.createObjectNode();
            std.writeTo(effective);
            if (in.has("question")) effective.set("question", in.get("question"));
            if (in.has("context")) effective.set("context", in.get("context"));
            return effective;
        }
        return in;
    }

    private PolicyClauseCatalog.ReviewProduct matchReview(JsonNode input) {
        for (PolicyClauseCatalog.ReviewProduct product : catalog.review())
            if (product.matches(input)) return product;
        return null;
    }

    static PolicyQaContext parseContext(JsonNode context) {
        if (context == null || !context.isObject()) return null;
        Boolean coveredEvent = context.path("coveredEvent").isBoolean() ? context.path("coveredEvent").booleanValue()
                : null;
        Integer arrivalDelay = null;
        JsonNode delay = context.path("arrivalDelayMinutes");
        if (delay.isNumber() && Double.isFinite(delay.doubleValue())
                && delay.doubleValue() == Math.rint(delay.doubleValue())
                && delay.doubleValue() >= Integer.MIN_VALUE && delay.doubleValue() <= Integer.MAX_VALUE)
            arrivalDelay = (int) delay.doubleValue();
        return new PolicyQaContext(text(context, "source"), text(context, "flightStatus"),
                text(context, "departureUtc"), text(context, "policyStatus"), coveredEvent, arrivalDelay);
    }

    static String contextText(PolicyQaContext ctx, PolicyClauseCatalog.ReviewProduct product) {
        if (ctx == null) return "";
        if ("POLICY".equals(ctx.source())) {
            String status = switch (ctx.policyStatus() == null ? "" : ctx.policyStatus()) {
                case "ACTIVE" -> "已生效";
                case "EXPIRED" -> "已到期";
                case "CANCELLED" -> "已取消";
                case "PENDING" -> "待生效";
                default -> null;
            };
            if (status == null) return "";
            if ("ARRIVED".equals(ctx.flightStatus()) && ctx.arrivalDelayMinutes() != null)
                return "保单" + status + "。该航班已到达，到达延误记录为" + ctx.arrivalDelayMinutes() + "分钟。";
            return "保单" + status + "。" + flightText(ctx, product);
        }
        return flightText(ctx, product);
    }

    static String flightText(PolicyQaContext ctx, PolicyClauseCatalog.ReviewProduct product) {
        if ("SCHEDULED".equals(ctx.flightStatus())) {
            Instant departure = parseInstant(ctx.departureUtc());
            if (departure != null) {
                Instant cutoff = departure.minusSeconds(60L * product.cutoffMinutes());
                ZonedDateTime shanghai = cutoff.atZone(ZoneId.of("Asia/Shanghai"));
                return "该航班处于计划状态，投保截止时间为北京时间" + SHANGHAI_TIME.format(shanghai) + "。";
            }
        }
        if (ctx.flightStatus() == null) return "";
        return switch (ctx.flightStatus()) {
            case "SCHEDULED" -> "该航班处于计划状态。";
            case "CANCELLED" -> "该航班已取消。";
            case "ARRIVED" -> "该航班已到达。";
            case "DEPARTED" -> "该航班已起飞。";
            case "DIVERTED" -> "该航班已改降，需人工核验。";
            default -> "";
        };
    }

    static Instant parseInstant(String value) {
        if (value == null) return null;
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    static List<PolicyRagRow> articles(List<PolicyClauseCatalog.ClauseEntry> entries, String... numbers) {
        var result = new ArrayList<PolicyRagRow>();
        for (var number : numbers) {
            entries.stream().filter(e -> "SIM".equals(e.kind()) && e.id().endsWith("-" + number))
                    .findFirst().ifPresent(e -> result.add(new PolicyRagRow(e,null,null,null)));
        }
        return result;
    }

    static ArrayNode citations(List<PolicyRagRow> rows) {
        ArrayNode array = JSON.createArrayNode();
        for (PolicyRagRow row : rows) {
            PolicyClauseCatalog.ClauseEntry entry = row.entry();
            ObjectNode node = JSON.createObjectNode();
            node.put("id", entry.id());
            node.put("title", entry.title());
            node.put("version", entry.version());
            node.put("article", entry.article());
            node.put("url", entry.url());
            node.put("body", entry.body());
            node.put("kind", entry.kind());
            node.put("sha256", PolicyRagUtil.sha256Hex(entry.body()));
            double score = row.score() == null ? 0 : row.score();
            double rounded = BigDecimal.valueOf(score).setScale(6, RoundingMode.HALF_UP).doubleValue();
            if (rounded == 0) node.put("score", 0);
            else if (rounded == Math.rint(rounded)) node.put("score", (long) rounded);
            else node.put("score", rounded);
            array.add(node);
        }
        return array;
    }

    static ObjectNode noEvidence() {
        ObjectNode node = JSON.createObjectNode();
        node.put("answer", NO_EVIDENCE_ANSWER);
        node.put("mode", "NO_EVIDENCE");
        node.set("citations", JSON.createArrayNode());
        return node;
    }

    static String resultText(ObjectNode trial, PolicyClauseCatalog.ReviewProduct product) {
        boolean pay = "PAY".equals(trial.get("direction").asText());
        return "按保障期内正常到达计算，延误" + trial.get("arrivalDelayMinutes").asInt() + "分钟"
                + (pay ? "达到" : "未达到") + product.delayThresholdMinutes() + "分钟门槛，"
                + (pay ? "赔付" + shortAmount(product.payoutAmount()) + "元。" : "不赔付。");
    }

    static String shortAmount(String value) {
        return value.replaceFirst("\\.00$", "");
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

}
