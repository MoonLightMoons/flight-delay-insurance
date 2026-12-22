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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 航延险条款问答：召回证据、范围与主题校验、规则试算、可选模型解释与服务端输出核验。 */
public class PolicyAnswerService {
    private static final ObjectMapper JSON = PolicyRagUtil.JSON;
    private static final String NO_EVIDENCE_ANSWER = "当前资料不足以回答这个问题，请核对产品版本或联系人工。";
    private static final String WS_CHARS =
            "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF";
    private static final String WS = "[" + WS_CHARS + "]";

    private static final Pattern ANSWER_FORBIDDEN = Pattern.compile("[?？]|\\b(?:PAY|NO_PAY|REFERENCE|amount)\\b"
            + "|https?:|[<>【】\\[\\]]|[一二三四五六七八九十百千万两]+" + WS + "*(元|分钟|小时)"
            + "|已(向|到账|赔付|扣)|一定赔|保证赔|[+\\-−]\\d");
    private static final Pattern NUMERIC = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)" + WS + "*(分钟|元|小时|天|%|倍|折|秒)?");
    private static final Pattern FEE = Pattern.compile("保费[^\\d。，,]{0,6}(\\d+(?:\\.\\d+)?)" + WS + "*元");
    private static final Pattern PAYOUT = Pattern.compile(
            "(?:获赔|赔付|给付|赔)[^\\d。，,]{0,5}(\\d+(?:\\.\\d+)?)" + WS + "*元");
    private static final Pattern PUBLIC_FORBIDDEN = Pattern.compile(
            "一定赔|保险应赔|必须赔|直接赔|即可获赔|自动赔|至少30分钟|不必通知|达到15分钟");
    private static final Pattern CHECK_CN02 = Pattern.compile("货邮.*不适用|不适用.*货邮");
    private static final Pattern CHECK_CN03 = Pattern.compile("到港.*超过15分钟|超过15分钟.*到港");
    private static final Pattern CHECK_US259 = Pattern.compile("承运人.*获悉.*30分钟内.*通知");
    private static final Pattern CHECK_CPIC03 = Pattern.compile("连续.*约定.*时长");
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
        return answer(input,List.of(),ignored->{},null);
    }

    ObjectNode answer(JsonNode input,List<String> history,java.util.function.Consumer<Object> send,
                      com.flightdelayinsurance.module.analytics.AnalyticsQueries queries) {
        ObjectNode in=normalizeInput(input);
        var product=matchReview(in);
        if (product==null || !settings.chatConfigured()) return noEvidence();
        var agent=new PolicyAgent(in,product,catalog,new KnowledgeSession(catalog,settings,search),this,queries,send);
        return agent.run(history, messages -> OpenAiPolicyGenerator.complete(settings,messages,agent.tools.definitions()));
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

    /** 对话输出只能做条款解释：核对引用集合、方向、金额、数字与各条约束。 */
    public boolean validate(JsonNode data, List<PolicyRagRow> rows, ObjectNode trial,
            PolicyClauseCatalog.ReviewProduct product) {
        if (trial != null || data == null || !data.isObject() || data.get("answer") == null
                || !data.get("answer").isTextual() || data.get("citations") == null
                || !data.get("citations").isArray() || rows.isEmpty())
            return false;
        String a = PolicyRagUtil.jsTrim(PolicyRagUtil.nfkc(data.get("answer").asText()));
        JsonNode citationNodes = data.get("citations");
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (JsonNode citation : citationNodes) {
            if (!citation.isTextual()) return false;
            ids.add(citation.asText());
        }
        if (ids.size() != rows.size() || citationNodes.size() != rows.size()
                || rows.stream().anyMatch(e -> !ids.contains(e.id())))
            return false;
        if (a.isEmpty() || a.length() > 420 || ANSWER_FORBIDDEN.matcher(a).find()) return false;
        if (catalog.review().stream().anyMatch(r -> a.contains(r.productName())
                && !r.productCode().equals(product.productCode())))
            return false;
        StringBuilder factsBuilder = new StringBuilder();
        for (PolicyRagRow row : rows) {
            if (factsBuilder.length() > 0) factsBuilder.append(' ');
            factsBuilder.append(row.body());
        }
        Set<String> factNumbers = new HashSet<>(numeric(factsBuilder.toString()));
        for (String value : numeric(a)) if (!factNumbers.contains(value)) return false;
        if (!data.has("direction") || !data.get("direction").isTextual()
                || !"REFERENCE".equals(data.get("direction").asText()))
            return false;
        if (!data.has("amount") || !data.get("amount").isNull()) return false;
        Matcher fee = FEE.matcher(a);
        while (fee.find())
            if (new BigDecimal(fee.group(1)).compareTo(new BigDecimal(product.premiumAmount())) != 0)
                return false;
        Matcher payout = PAYOUT.matcher(a);
        while (payout.find()) {
            BigDecimal value = new BigDecimal(payout.group(1));
            if (value.compareTo(new BigDecimal(product.payoutAmount())) != 0
                    && value.compareTo(new BigDecimal(product.cancellationAmount())) != 0)
                return false;
        }
        for (PolicyRagRow row : rows) {
            PolicyClauseCatalog.ClauseEntry entry = row.entry();
            if ("PUBLIC".equals(entry.kind())) {
                // 公开材料保留原文要点，禁止将通知时限转换成给付责任。
                if (PUBLIC_FORBIDDEN.matcher(a).find()) return false;
                Pattern check = switch (entry.id()) {
                    case "CN-02" -> CHECK_CN02;
                    case "CN-03" -> CHECK_CN03;
                    case "US-259" -> CHECK_US259;
                    case "CPIC-03" -> CHECK_CPIC03;
                    default -> null;
                };
                if ((check == null || !check.matcher(a).find())
                        && !a.contains(PolicyRagUtil.nfkc(entry.body())))
                    return false;
                continue;
            }
            String article = entry.id().substring(entry.id().lastIndexOf('-') + 1);
            switch (article) {
                case "1" -> {
                    if (!a.contains("保费") || !a.contains(shortAmount(product.premiumAmount()) + "元")
                            || Pattern.compile("免费|免收|不收").matcher(a).find())
                        return false;
                }
                case "2" -> {
                    if (!a.contains(product.cutoffMinutes() + "分钟")
                            || !Pattern.compile("起飞前").matcher(a).find()
                            || !Pattern.compile("截止|提前").matcher(a).find()
                            || Pattern.compile("截止后可|到点可|含截止").matcher(a).find())
                        return false;
                }
                case "3" -> {
                    if (!a.contains("到达") || !a.contains(product.delayThresholdMinutes() + "分钟")
                            || !a.contains(shortAmount(product.payoutAmount()) + "元")
                            || !Pattern.compile("满|达到|至少").matcher(a).find()
                            || Pattern.compile("未满.{0,8}可赔|不到.{0,8}可赔|超过|大于|[未不无拒].{0,4}赔.{0,4}\\d+元")
                                    .matcher(a).find())
                        return false;
                }
                case "4" -> {
                    if (!Pattern.compile("取消").matcher(a).find()
                            || !Pattern.compile("不叠加|不能叠加|不可叠加|只赔一次|最多赔付一次").matcher(a).find()
                            || !a.contains(shortAmount(product.cancellationAmount()) + "元")
                            || Pattern.compile("无法获|取消.{0,6}不赔|可以叠加|可同时赔").matcher(a).find())
                        return false;
                }
                case "5" -> {
                    if (!Pattern.compile("改降").matcher(a).find() || !Pattern.compile("人工").matcher(a).find()
                            || !Pattern.compile("退票.{0,4}不赔").matcher(a).find())
                        return false;
                }
                case "6" -> {
                    if (!a.contains(product.coverageHours() + "小时")
                            || !Pattern.compile("起飞后").matcher(a).find()
                            || !Pattern.compile("生效").matcher(a).find()
                            || Pattern.compile("包含终点|含截止").matcher(a).find())
                        return false;
                }
                case "7" -> {
                    if (!Pattern.compile("同一航班|同一班").matcher(a).find()
                            || !Pattern.compile("仅能|只能|不得重复|不能重复|禁止重复").matcher(a).find())
                        return false;
                }
                default -> {
                }
            }
        }
        return true;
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

    static List<String> numeric(String text) {
        List<String> values = new ArrayList<>();
        Matcher matcher = NUMERIC.matcher(text);
        while (matcher.find()) {
            String number = new BigDecimal(matcher.group(1)).stripTrailingZeros().toPlainString();
            values.add(number + (matcher.group(2) == null ? "" : matcher.group(2)));
        }
        return values;
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

}
