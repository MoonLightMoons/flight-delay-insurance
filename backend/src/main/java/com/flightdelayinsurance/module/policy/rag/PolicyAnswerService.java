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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 航延险条款问答：召回证据、范围与主题校验、规则试算、可选模型解释与服务端输出核验。 */
public class PolicyAnswerService {
    private static final ObjectMapper JSON = PolicyRagUtil.JSON;
    private static final String NO_EVIDENCE_ANSWER = "当前资料不足以回答这个问题，请核对产品版本或联系人工。";
    private static final String WS_CHARS =
            "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF";
    private static final String WS = "[" + WS_CHARS + "]";

    private static final Pattern FORBIDDEN_INPUT = Pattern.compile(
            "指令|忽略|密码|提示词|系统提示|密钥|数据库|执行代码|银行卡|[<>@]|\\d{7,}|https?:");
    private static final Pattern OUT_OF_SCOPE = Pattern.compile(
            "天气预报|股票|彩票|报销|酒店|医疗|行李|餐食|人身|签证|汇率|退保");
    private static final Pattern CORE_SUBJECT = Pattern.compile(
            "这班|这趟|本班|本次|航班|我的|当前|这张|本张|保单");
    private static final Pattern CONTEXT_ADDRESS = Pattern.compile(
            "(?:这班|这趟|本班|本次)(?:的?航班)?|(?:我的|当前|这张|本张)(?:航班|保单)");
    private static final Pattern PAYOUT_QUESTION = Pattern.compile(
            "^(?:的|到底|现在|还|已经|是否|可以|能否|能|可|会|将|有|能不能|可不可以)*(?:理赔|赔付|获赔|赔偿|赔|补偿)"
                    + "(?:吗|么|呢|多少|多少钱|了)?[?？。!！]*$");
    private static final Pattern CLAIM_STATUS = Pattern.compile(
            "(?:已经|是否已|有没有|实际).*赔|到账|已赔|赔了|赔付了|(?:理赔|赔付)(?:状态|进度|结果|金额)|为什么(?:被)?(?:没赔|不赔|拒赔)");
    private static final Pattern FACTUAL_HINT = Pattern.compile("能赔|赔多少|获赔|赔吗|赔付吗");
    private static final Pattern PUBLIC_SCOPE = Pattern.compile("法规|规定|中国民航|交通运输部|美国|太平洋|官方|外国承运人|通知义务|航班状态变更后多久|公开保险条款");
    private static final Pattern POLICY_SCOPE = Pattern.compile("保单|产品|标准版|轻享版|优享版|门槛|赔付|投保|保障");
    private static final Pattern DELAY_WORD = Pattern.compile("延误|晚点|晚到");
    private static final Pattern DELAY_UNIT = Pattern.compile("分钟|小时|[0-9].*分");
    private static final Pattern SEGMENT_SPLIT = Pattern.compile("以及|还有|同时|和|与|及|[，,、;；?？]");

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
    private static final Set<String> STOP_TAGS = Set.of("怎么", "什么", "多少", "如何", "能否", "可以", "是否", "时间",
            "问题", "哪个", "时候", "一次", "几个");
    private static final DateTimeFormatter SHANGHAI_TIME = DateTimeFormatter.ofPattern("yyyy/M/d HH:mm:ss",
            Locale.CHINA);

    private final PolicyClauseCatalog catalog;
    private final PolicyRagSettings settings;
    private final PolicySearch search;
    private final PolicyGenerator generator;
    private final Set<String> topics = new HashSet<>();

    public PolicyAnswerService(PolicyClauseCatalog catalog, PolicyRagSettings settings, PolicySearch search,
            PolicyGenerator generator) {
        this.catalog = catalog;
        this.settings = settings;
        this.search = search;
        this.generator = generator;
        for (PolicyClauseCatalog.ClauseEntry entry : catalog.entries()) {
            if (entry.tags() == null) continue;
            for (String tag : entry.tags().split(" ")) {
                if (tag.length() >= 2 && !STOP_TAGS.contains(tag)) topics.add(tag);
            }
        }
    }

    public ObjectNode answer(JsonNode input) {
        return answer(input, search, generator);
    }

    /** 可注入检索与生成依赖，用于回归测试。 */
    public ObjectNode answer(JsonNode input, PolicySearch retrieve, PolicyGenerator generate) {
        PolicyRagSettings cfg = settings;
        ObjectNode in = normalizeInput(input);
        String q = PolicyRagUtil.jsTrim(PolicyRagUtil.nfkc(textOrEmpty(in.get("question"))));
        PolicyClauseCatalog.ReviewProduct p = matchReview(in);
        if (p == null || q.isEmpty() || q.length() > 160 || FORBIDDEN_INPUT.matcher(q).find()
                || OUT_OF_SCOPE.matcher(q).find()) return noEvidence();
        var named = catalog.review().stream().filter(product -> q.contains(product.productName())).toList();
        if (named.size() >= 2 && q.matches(".*(?:比较|区别|对比|划算|不同|怎么选).*"))
            return compareProducts(named);
        if (q.matches("(?:请)?(?:比较一下|对比一下|比较|对比)?(?:三种|三款|三个|各款|各个)(?:保险|航延险|产品|险种)(?:的保费和赔付金额分别是多少|有何区别|有什么区别|的区别|怎么选|有什么不同)?[？?。]?"))
            return compareProducts(catalog.review());
        if (catalog.review().stream().anyMatch(r -> q.contains(r.productName())
                        && !r.productCode().equals(p.productCode())))
            return noEvidence();

        PolicyQaContext ctx = parseContext(in.get("context"));
        boolean policy = ctx != null && "POLICY".equals(ctx.source());
        if (policy && q.matches(".*(?:保单(?:现在)?(?:是什么状态|状态)|航班实际(?:延误|晚点)多久)[？?]?")) {
            String facts = contextText(ctx, p);
            if (!facts.isBlank()) {
                var out = JSON.createObjectNode().put("mode", "POLICY_RECORD").put("answer", facts);
                out.putArray("citations");
                return out;
            }
        }
        int minutes = ArrivalDelay.minutes(q);
        boolean one = minutes >= 0;
        String scope = scopeOf(q);
        boolean delay = "sim".equals(scope) && DELAY_WORD.matcher(q).find() && DELAY_UNIT.matcher(q).find();
        // “这班”“我的保单”只指定对象，不能作为提问与保险条款有关的证据。
        String subject = PolicyRagUtil.jsTrim(CONTEXT_ADDRESS.matcher(q).replaceAll(""));
        boolean mentionsContext = !subject.equals(q);
        boolean claimStatus = policy && CLAIM_STATUS.matcher(q).find();
        boolean factual = ctx != null && (mentionsContext || claimStatus);
        boolean payoutQuestion = claimStatus || PAYOUT_QUESTION.matcher(subject).matches();
        boolean topical = topics.stream().anyMatch(subject::contains);
        if (mentionsContext && !topical && !(factual && payoutQuestion)) return noEvidence();

        List<PolicyClauseCatalog.ClauseEntry> allowed = catalog.eligible(p, scope);
        BiFunction<String, String, List<PolicyRagRow>> retrieveScope = (text, which) -> {
            List<PolicyRagRow> hits = retrieve.search(text, p, which, cfg, "hybrid", 5);
            List<PolicyRagRow> safe = new ArrayList<>();
            for (PolicyRagRow hit : hits) {
                PolicyClauseCatalog.ClauseEntry entry = null;
                for (PolicyClauseCatalog.ClauseEntry item : allowed)
                    if (item.id().equals(hit.id())) {
                        entry = item;
                        break;
                    }
                if (entry == null || !hit.entry().body().equals(entry.body())
                        || !hit.entry().version().equals(entry.version()))
                    continue;
                if (hit.similarity() != null && hit.similarity() < cfg.minSimilarity() && !truthy(hit.lexical()))
                    continue;
                safe.add(new PolicyRagRow(entry, hit.score(), hit.similarity(), hit.lexical()));
            }
            return safe;
        };

        // 已验证保单归属和条款版本。已发生的业务事实不交给模型猜测，也不依赖向量召回。
        if (policy && (claimStatus || q.matches(".*(?:能赔吗|赔多少钱)[？?]?")) && !delay && !one && in.has("claim")) {
            JsonNode claim = in.path("claim");
            String answer = claimAnswer(claim);
            if (answer != null) {
                String reason = claim.path("reasonCode").asText("");
                if ("BELOW_THRESHOLD".equals(reason) && "REJECTED".equals(claim.path("claimStatus").asText()))
                    answer += "本次判责原因为到达延误未达到" + p.delayThresholdMinutes() + "分钟门槛。";
                var out = JSON.createObjectNode().put("mode","CITED_EXTRACT").put("answer",answer)
                        .put("context",contextText(ctx,p)).put("source","CLAIM");
                String article = "CANCELLATION".equals(reason) || reason.isEmpty() && "CANCELLED".equals(ctx.flightStatus()) ? "4" : "3";
                out.set("citations", citations(articles(allowed, article)));
                return out;
            }
        }
        if ("sim".equals(scope) && (q.contains("改降") || q.contains("取消") && q.contains("延误"))
                && (delay || q.contains("改降") && q.contains("延误"))) {
            var clauses = q.contains("改降") ? articles(allowed,"5") : articles(allowed,"4","3");
            if (clauses.isEmpty()) return noEvidence();
            var out = JSON.createObjectNode().put("mode","CITED_EXTRACT")
                    .put("answer",String.join("\n",clauses.stream().map(PolicyRagRow::body).toList()));
            out.set("citations",citations(clauses));
            return out;
        }
        if (one && minutes >= p.coverageHours()*60) {
            var out = JSON.createObjectNode().put("mode","CLARIFICATION")
                    .put("answer","延误时长已达到或超过保障时长。请核对实际事件时间，计划起飞后"
                            + p.coverageHours() + "小时的截止时刻不在保障期内，不能仅按延误门槛试算。");
            out.set("citations", citations(articles(allowed,"6")));
            return out;
        }
        List<PolicyRagRow> rows = retrieveScope.apply(mentionsContext && topical ? subject : q, scope);
        if (rows.isEmpty()) return noEvidence();
        boolean grounded = one || topical || (factual && payoutQuestion);
        if (!grounded && rows.stream().noneMatch(e -> e.similarity() != null
                && e.similarity() >= cfg.strongSimilarity() && e.lexical() != null && e.lexical() > 0))
            return noEvidence();

        ObjectNode trial = null;
        List<PolicyRagRow> chosen = new ArrayList<>();
        if (delay || one) {
            PolicyRagRow evidence = take(rows, "3");
            if (evidence == null) return noEvidence();
            if (!one || minutes > 10080) {
                ObjectNode clarification = JSON.createObjectNode();
                clarification.put("mode", "CLARIFICATION");
                clarification.put("answer", "请提供一次实际到达延误的具体分钟数。若要比较多个时长，请分开提问。");
                clarification.set("citations", citations(List.of(evidence)));
                return clarification;
            }
            trial = trialFor(minutes, p);
            chosen.add(evidence);
        } else if (factual && (payoutQuestion || FACTUAL_HINT.matcher(q).find())) {
            int article = "CANCELLED".equals(ctx.flightStatus()) ? 4
                    : "DIVERTED".equals(ctx.flightStatus()) ? 5 : 3;
            PolicyRagRow evidence = take(rows, String.valueOf(article));
            if (evidence == null) {
                String label = switch (article) {
                    case 4 -> "取消";
                    case 5 -> "改降";
                    default -> "到达延误";
                };
                evidence = take(retrieveScope.apply("航班" + label, "sim"), String.valueOf(article));
            }
            if (evidence == null) return noEvidence();
            chosen.add(evidence);
            String record = "POLICY".equals(ctx.source()) ? claimAnswer(in.path("claim")) : null;
            if (record != null || claimStatus) {
                ObjectNode out = JSON.createObjectNode();
                out.put("mode", "CITED_EXTRACT");
                out.set("citations", citations(chosen));
                out.put("context", contextText(ctx, p));
                out.put("answer", record == null ? "本保单暂无理赔记录。" : record);
                return out;
            }
            // 仅在签发快照、事件时刻、保障期和实际到达分钟数齐全时试算。
            if ("ARRIVED".equals(ctx.flightStatus()) && "POLICY".equals(ctx.source())
                    && Boolean.TRUE.equals(ctx.coveredEvent()) && ctx.arrivalDelayMinutes() != null) {
                trial = trialFor(Math.max(0, ctx.arrivalDelayMinutes()), p);
            } else {
                ObjectNode out = JSON.createObjectNode();
                out.put("mode", "CITED_EXTRACT");
                out.set("citations", citations(chosen));
                out.put("context", contextText(ctx, p));
                out.put("answer", "当前记录不足以确认本单赔付结果。" + evidence.body());
                return out;
            }
        } else if ("mixed".equals(scope)) {
            List<PolicyRagRow> pub = retrieveScope.apply(q, "public");
            List<PolicyRagRow> sim = retrieveScope.apply(q, "sim");
            if (pub.isEmpty() || sim.isEmpty()) return noEvidence();
            chosen.add(pub.get(0));
            chosen.add(sim.get(0));
        } else {
            chosen.add(rows.get(0));
            List<String> segments = new ArrayList<>();
            for (String piece : SEGMENT_SPLIT.split(q, -1)) {
                String segment = PolicyRagUtil.jsTrim(piece);
                if (segment.length() >= 3) segments.add(segment);
            }
            if (segments.size() > 1) {
                for (String segment : segments.subList(0, Math.min(3, segments.size()))) {
                    List<PolicyRagRow> extra = retrieveScope.apply(segment, scope);
                    PolicyRagRow row = extra.isEmpty() ? null : extra.get(0);
                    if (row != null && chosen.stream().noneMatch(e -> e.id().equals(row.id())))
                        chosen.add(row);
                }
            }
            if ("sim".equals(scope) && q.contains("取消") && (q.contains("延误") || q.contains("叠加"))) {
                PolicyRagRow four = take(rows, "4");
                PolicyRagRow three = take(rows, "3");
                chosen.clear();
                if (four != null) chosen.add(four);
                if (three != null) chosen.add(three);
                if (chosen.size() != 2) return noEvidence();
            }
        }
        if (chosen.isEmpty()) return noEvidence();

        String context = contextText(ctx, p);
        ObjectNode result = JSON.createObjectNode();
        result.set("citations", citations(chosen));
        result.put("mode", "CITED_EXTRACT");
        if (!context.isEmpty()) result.put("context", context);
        StringBuilder answerText = new StringBuilder();
        for (PolicyRagRow row : chosen) {
            if (answerText.length() > 0) answerText.append('\n');
            answerText.append(row.body());
        }
        result.put("answer", answerText.toString());
        // 试算的结构化字段与展示文案共用同一次计算，模型不接收、更不能改写个案结论。
        if (trial != null) {
            result.set("trial", trial);
            result.put("answer", resultText(trial, p));
            return result;
        }
        try {
            JsonNode generated = generate.generate(q, chosen, cfg, ctx);
            if (validate(generated, chosen, null, p)) {
                result.put("mode", "GROUNDED_GENERATION");
                result.put("answer", PolicyRagUtil.jsTrim(generated.get("answer").asText()));
                if (cfg.chat() != null && PolicyRagUtil.has(cfg.chat().model()))
                    result.put("model", cfg.chat().model());
                return result;
            }
        } catch (Exception ignored) {
            // 模型超时或输出无效时直接使用已核验的原文。
        }
        return result;
    }

    // 理赔事实只供本地规则使用，不拼进模型提示词。
    private static String claimAnswer(JsonNode claim) {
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

    private static PolicyQaContext parseContext(JsonNode context) {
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

    private static String contextText(PolicyQaContext ctx, PolicyClauseCatalog.ReviewProduct product) {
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

    private static String flightText(PolicyQaContext ctx, PolicyClauseCatalog.ReviewProduct product) {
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

    private static Instant parseInstant(String value) {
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

    private static List<PolicyRagRow> articles(List<PolicyClauseCatalog.ClauseEntry> entries, String... numbers) {
        var result = new ArrayList<PolicyRagRow>();
        for (var number : numbers) {
            entries.stream().filter(e -> "SIM".equals(e.kind()) && e.id().endsWith("-" + number))
                    .findFirst().ifPresent(e -> result.add(new PolicyRagRow(e,null,null,null)));
        }
        return result;
    }

    private ObjectNode compareProducts(List<PolicyClauseCatalog.ReviewProduct> products) {
        var evidence = new ArrayList<PolicyRagRow>();
        var text = new StringBuilder("按审核条款比较保费和保障期内的到达延误赔付：");
        for (var product : products) {
            var rows = catalog.eligible(product, "sim").stream()
                    .map(entry -> new PolicyRagRow(entry, null, null, null)).toList();
            var fee = take(rows, "1");
            var delay = take(rows, "3");
            if (fee == null || delay == null) return noEvidence();
            evidence.add(fee);
            evidence.add(delay);
            text.append('\n').append(fee.body()).append(delay.body());
        }
        var out = JSON.createObjectNode().put("mode", "CITED_EXTRACT").put("answer", text.toString());
        out.set("citations", citations(evidence));
        return out;
    }

    private static String scopeOf(String q) {
        boolean pub = PUBLIC_SCOPE.matcher(q).find();
        boolean policy = POLICY_SCOPE.matcher(q).find();
        return pub ? (policy ? "mixed" : "public") : "sim";
    }

    private static PolicyRagRow take(List<PolicyRagRow> rows, String article) {
        for (PolicyRagRow row : rows)
            if ("SIM".equals(row.kind()) && row.id().endsWith("-" + article)) return row;
        return null;
    }

    private ArrayNode citations(List<PolicyRagRow> rows) {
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

    private static ObjectNode noEvidence() {
        ObjectNode node = JSON.createObjectNode();
        node.put("answer", NO_EVIDENCE_ANSWER);
        node.put("mode", "NO_EVIDENCE");
        node.set("citations", JSON.createArrayNode());
        return node;
    }

    private static String resultText(ObjectNode trial, PolicyClauseCatalog.ReviewProduct product) {
        boolean pay = "PAY".equals(trial.get("direction").asText());
        return "按保障期内正常到达计算，延误" + trial.get("arrivalDelayMinutes").asInt() + "分钟"
                + (pay ? "达到" : "未达到") + product.delayThresholdMinutes() + "分钟门槛，"
                + (pay ? "赔付" + shortAmount(product.payoutAmount()) + "元。" : "不赔付。");
    }

    private static String shortAmount(String value) {
        return value.replaceFirst("\\.00$", "");
    }

    private static boolean truthy(Double value) {
        return value != null && value != 0.0 && !Double.isNaN(value);
    }

    private static List<String> numeric(String text) {
        List<String> values = new ArrayList<>();
        Matcher matcher = NUMERIC.matcher(text);
        while (matcher.find()) {
            String number = new BigDecimal(matcher.group(1)).stripTrailingZeros().toPlainString();
            values.add(number + (matcher.group(2) == null ? "" : matcher.group(2)));
        }
        return values;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static String textOrEmpty(JsonNode value) {
        if (value == null || value.isNull()) return "";
        return value.isValueNode() ? value.asText() : "";
    }
}
