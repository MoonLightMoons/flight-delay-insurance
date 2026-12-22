package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 条款问答回归用例（由原遗留脚本的单元测试迁移），覆盖分片、稀疏检索、RRF、规则试算与问答核验。 */
class PolicyRagTest {
    private static final PolicyClauseCatalog CATALOG = PolicyClauseCatalog.defaultCatalog();
    private static final PolicyRagSettings EMPTY = PolicyRagSettings.fromMap(Map.of());
    private static final PolicyClauseCatalog.ReviewProduct PRODUCT = CATALOG.review().stream()
            .filter(p -> "STD".equals(p.productCode())).findFirst().orElseThrow();
    private static final PolicyClauseCatalog.ClauseEntry TERMS = get("STD-1.0-3");
    private final PolicyAnswerService service = new PolicyAnswerService(CATALOG, EMPTY, null, null);

    @Test
    void normalizesUnambiguousArrivalDurationsOnly() {
        assertEquals(120,ArrivalDelay.minutes("到达延误两小时赔吗"));
        assertEquals(119,ArrivalDelay.minutes("到达延误1小时59分钟赔吗"));
        assertEquals(90,ArrivalDelay.minutes("到达延误1.5小时赔吗"));
        for (String q : List.of("起飞延误2小时赔吗","到达延误不到两小时","到达延误-1分钟","到达延误1小时80分钟","到达延误1.5分钟"))
            assertEquals(-1,ArrivalDelay.minutes(q),q);
        var search = searchRows(TERMS);
        assertFalse(service.answer(input(PRODUCT,"到达延误2880分钟赔吗"),search,null).has("trial"));
        assertEquals(4,service.answer(input(PRODUCT,"轻享版和标准版有什么区别？"),search,null).path("citations").size());
    }

    @Test
    void claimAmountUsesActualRecordWithoutModelOrSearch() {
        for (String q : List.of("我的理赔金额是多少？","我的赔付金额是多少？","为什么没赔？","我的保单为什么被拒赔？")) {
            var in = input(PRODUCT,q);
            in.putObject("context").put("source","POLICY").put("flightStatus","ARRIVED");
            in.putObject("claim").put("claimStatus","REJECTED").put("reasonCode","BELOW_THRESHOLD");
            var answer = service.answer(in,null,null);
            assertTrue(answer.path("answer").asText().contains("0.00"),q);
            assertEquals("STD-1.0-3",answer.at("/citations/0/id").asText());
        }
    }

    @Test
    void paidCancellationRequiresMatchingLedgerAndNeverCallsModel() {
        var in = input(PRODUCT, "这张保单已经赔付了吗？");
        in.putObject("context").put("source", "POLICY").put("flightStatus", "CANCELLED");
        var claim = in.putObject("claim").put("claimStatus", "PAID").put("amount", "200.00");
        int[] calls = {0};
        var search = searchRows(get("STD-1.0-4"));
        assertTrue(service.answer(in, search, failingGeneration(calls)).path("answer").asText().contains("尚未核实"));
        claim.put("credited", "200.00");
        var answer = service.answer(in, search, failingGeneration(calls));
        assertTrue(answer.path("answer").asText().contains("已赔付 200.00 元"));
        assertEquals(1, answer.path("citations").size());
        assertEquals(0, calls[0]);
    }

    @Test
    void packagedClausesMatchRepositoryCatalog() {
        PolicyClauseCatalog packaged = PolicyClauseCatalog.loadPackaged();
        assertEquals(CATALOG.review(), packaged.review());
        assertEquals(CATALOG.entries(), packaged.entries());
    }

    private static PolicyClauseCatalog.ClauseEntry get(String id) {
        return CATALOG.entries().stream().filter(e -> e.id().equals(id)).findFirst().orElseThrow();
    }

    private static List<PolicyRagRow> rows(PolicyClauseCatalog.ClauseEntry... entries) {
        return Arrays.stream(entries).map(e -> new PolicyRagRow(e, null, null, null)).toList();
    }

    private static PolicySearch searchRows(List<PolicyRagRow> result) {
        return (text, product, scope, cfg, strategy, limit) -> result;
    }

    private static PolicySearch searchRows(PolicyClauseCatalog.ClauseEntry... entries) {
        return searchRows(rows(entries));
    }

    private static PolicyGenerator failingGeneration(int[] calls) {
        return (question, rows, cfg, ctx) -> {
            calls[0]++;
            throw new Exception("unavailable");
        };
    }

    private static ObjectNode input(PolicyClauseCatalog.ReviewProduct product, String question) {
        ObjectNode node = PolicyRagUtil.JSON.createObjectNode();
        product.writeTo(node);
        node.put("question", question);
        return node;
    }

    private static ObjectNode withContext(ObjectNode input, ObjectNode context) {
        input.set("context", context.deepCopy());
        return input;
    }

    private static JsonNode json(String text) {
        try {
            return PolicyRagUtil.JSON.readTree(text);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static List<String> citationIds(JsonNode result) {
        List<String> ids = new ArrayList<>();
        result.path("citations").forEach(node -> ids.add(node.path("id").asText()));
        return ids;
    }

    @Test
    void piecesKeepArticleAndVersionAndChangeOnlyModifiedClause() {
        List<PolicyPieces.Piece> a = PolicyPieces.pieces(CATALOG.entries(), "model-1");
        Set<String> known = a.stream().map(PolicyPieces.Piece::id).collect(Collectors.toSet());
        assertEquals(25, a.size());
        List<PolicyClauseCatalog.ClauseEntry> modified = CATALOG.entries().stream().map(e -> e.id().equals(TERMS.id())
                ? new PolicyClauseCatalog.ClauseEntry(e.id(), e.kind(), e.title(), e.version(), e.productCode(),
                        e.article(), e.tags(), e.body() + "修订。", e.url())
                : e).toList();
        Set<String> revised = PolicyPieces.pieces(modified, "model-1").stream()
                .map(PolicyPieces.Piece::id).collect(Collectors.toSet());
        assertEquals(25, revised.size());
        // 只改动一条条款时，只有该条款的片段 id 变化，其余片段在全量重建后可复用同一批 id。
        assertEquals(1, revised.stream().filter(id -> !known.contains(id)).count());
        // 换 Embedding 指纹后片段整体重算，与旧集合不可能撞 id，重建必须走全新集合。
        Set<String> otherModel = PolicyPieces.pieces(CATALOG.entries(), "model-2").stream()
                .map(PolicyPieces.Piece::id).collect(Collectors.toSet());
        assertEquals(0, otherModel.stream().filter(known::contains).count());

        String longBody = "分段条款。".repeat(150);
        PolicyClauseCatalog.ClauseEntry longEntry = new PolicyClauseCatalog.ClauseEntry(TERMS.id(), TERMS.kind(),
                TERMS.title(), TERMS.version(), TERMS.productCode(), TERMS.article(), TERMS.tags(), longBody,
                TERMS.url());
        List<PolicyPieces.Piece> longPieces = PolicyPieces.pieces(List.of(longEntry), "model-1");
        assertTrue(longPieces.size() > 1);
        assertEquals(longBody, longPieces.stream().map(PolicyPieces.Piece::text).collect(Collectors.joining()));
        assertTrue(longPieces.stream().allMatch(p -> "1.0".equals(p.entry().version())
                && TERMS.article().equals(p.entry().article())));
    }

    @Test
    void sparseIsDeduplicatedAndRrfPrefersCommonCandidates() {
        PolicySparse.SparseVector sparse = PolicySparse.sparse("到达延误 延误", false);
        assertEquals(sparse.indices().size(), new HashSet<>(sparse.indices()).size());
        List<Long> sorted = new ArrayList<>(sparse.indices());
        Collections.sort(sorted);
        assertEquals(sorted, sparse.indices());

        var fused = PolicyRagRrf.rrf(List.of(
                List.of(new PolicyRagRrf.Ranked("a", 1), new PolicyRagRrf.Ranked("b", 1)),
                List.of(new PolicyRagRrf.Ranked("c", 1), new PolicyRagRrf.Ranked("b", 1))));
        assertEquals("b", fused.get(0).id());
        assertEquals(7, CATALOG.eligible(PRODUCT, "sim").size());
        assertEquals(11, CATALOG.eligible(PRODUCT, "mixed").size());
        var old = new PolicyClauseCatalog.ReviewProduct(PRODUCT.productCode(), PRODUCT.productName(), "0.9",
                PRODUCT.premiumAmount(), PRODUCT.payoutAmount(), PRODUCT.cancellationAmount(),
                PRODUCT.delayThresholdMinutes(), PRODUCT.cutoffMinutes(), PRODUCT.coverageHours(),
                PRODUCT.exclusionText());
        assertEquals(0, CATALOG.eligible(old, "sim").size());
    }

    @Test
    void trialResultIsNeverReplacedByModelText() {
        ObjectNode trial = PolicyAnswerService.trialFor(120, PRODUCT);
        ObjectNode good = PolicyRagUtil.JSON.createObjectNode();
        good.put("answer", "到达时晚了120分钟，满足保障期内的理赔条件，可获赔200元。");
        good.putArray("citations").add(TERMS.id());
        good.put("direction", "PAY");
        good.put("amount", "200.00");
        assertFalse(service.validate(good, rows(TERMS), trial, PRODUCT));

        ObjectNode direction = good.deepCopy();
        direction.put("direction", "NO_PAY");
        ObjectNode amount = good.deepCopy();
        amount.put("amount", "300.00");
        ObjectNode citation = good.deepCopy();
        ((ArrayNode) citation.get("citations")).set(0, PolicyRagUtil.JSON.getNodeFactory().textNode("PLUS-1.0-3"));
        String[] answers = {"无法获得200元赔偿。", "到达延误120分钟，不能赔付200元。",
                "到达延误120分钟，可获赔300元。", "到达延误120分钟，满60分钟可获赔200元。"};
        assertFalse(service.validate(direction, rows(TERMS), trial, PRODUCT));
        assertFalse(service.validate(amount, rows(TERMS), trial, PRODUCT));
        assertFalse(service.validate(citation, rows(TERMS), trial, PRODUCT));
        for (String answer : answers) {
            ObjectNode bad = good.deepCopy();
            bad.put("answer", answer);
            assertFalse(service.validate(bad, rows(TERMS), trial, PRODUCT), answer);
        }
    }

    @Test
    void missingEvidenceRefusesAndComparisonIsClarifiedWithoutModel() {
        int[] calls = {0};
        PolicyGenerator fail = failingGeneration(calls);
        assertEquals("NO_EVIDENCE",
                service.answer(input(PRODUCT, "保费多少钱"), searchRows(List.of()), fail).path("mode").asText());
        assertEquals("CLARIFICATION", service.answer(input(PRODUCT, "到达延误不到120分钟赔吗"),
                searchRows(TERMS), fail).path("mode").asText());
        ObjectNode paid = service.answer(input(PRODUCT, "到达延误120分钟赔吗"), searchRows(TERMS), fail);
        assertEquals(paid.path("trial"), service.answer(input(PRODUCT, "到达延误2小时赔吗"),
                searchRows(TERMS), fail).path("trial"));
        assertEquals(6, service.answer(input(PRODUCT, "三种保险有什么区别？"),
                searchRows(TERMS), fail).path("citations").size());
        assertEquals("PAY", paid.at("/trial/direction").asText());
        assertEquals("NO_EVIDENCE", service.answer(input(PRODUCT, "到达延误120分钟赔吗"),
                searchRows(get("PLUS-1.0-3")), fail).path("mode").asText());
        assertEquals(0, calls[0]);
    }

    @Test
    void serviceEndpointsSeparateEmbeddingAndChatAndRejectPublicHttp() {
        assertThrows(PolicyRagException.class, () -> PolicyRagSettings.fromMap(
                Map.of("POLICY_CHAT_BASE_URL", "http://public.example.org/v1")));
        PolicyRagSettings cfg = PolicyRagSettings.fromMap(Map.of(
                "POLICY_EMBEDDING_BASE_URL", "https://embedding.example.org/v1",
                "POLICY_EMBEDDING_MODEL", "custom",
                "POLICY_CHAT_BASE_URL", "https://chat.example.org/v1",
                "POLICY_CHAT_MODEL", "chat"));
        PolicyRagHttp.Sender sender = (url, body, headers, method, timeout) ->
                json("{\"data\":[{\"index\":0,\"embedding\":[1,2]}]}");
        assertThrows(PolicyRagException.class, () -> PolicyRagHttp.embed(List.of("a", "b"), cfg, false, sender));
    }

    @Test
    void policyContextUsesActualDelayAndCoverageWindow() {
        Function<Boolean, ObjectNode> ask = covered -> {
            ObjectNode in = input(PRODUCT, "我的保单这班能赔吗");
            ObjectNode ctx = in.putObject("context");
            ctx.put("source", "POLICY");
            ctx.put("policyStatus", "EXPIRED");
            ctx.put("flightStatus", "ARRIVED");
            ctx.put("coveredEvent", covered);
            ctx.put("arrivalDelayMinutes", 127);
            return service.answer(in, searchRows(TERMS), (q, r, cfg, c) -> null);
        };
        ObjectNode ok = ask.apply(true);
        assertEquals("PAY", ok.at("/trial/direction").asText());
        assertEquals("200.00", ok.at("/trial/payoutAmount").asText());
        assertTrue(ok.path("context").asText().matches("(?s).*已到期.*127分钟.*"));
        assertFalse(ask.apply(false).has("trial"));
    }

    @Test
    void mutuallyExclusiveClausesAreBothCitedOrRefused() {
        Function<List<PolicyRagRow>, ObjectNode> run = list -> service.answer(
                input(PRODUCT, "取消和延误能叠加吗"), searchRows(list), (q, r, cfg, c) -> null);
        ObjectNode result = run.apply(rows(TERMS, get("STD-1.0-4")));
        assertEquals(List.of("STD-1.0-4", "STD-1.0-3"), citationIds(result));
        assertEquals("NO_EVIDENCE", run.apply(rows(TERMS)).path("mode").asText());
    }

    @Test
    void previewContextComputesBeijingCutoffTime() {
        ObjectNode in = input(PRODUCT, "最晚什么时候能投保");
        ObjectNode ctx = in.putObject("context");
        ctx.put("source", "PREVIEW");
        ctx.put("flightStatus", "SCHEDULED");
        ctx.put("departureUtc", "2026-12-30T19:00:00Z");
        ObjectNode result = service.answer(in, searchRows(get("STD-1.0-2")), (q, r, cfg, c) -> null);
        assertTrue(result.path("context").asText().contains("2026/12/31 01:00:00"));
    }

    @Test
    void previewInputUsesStandardProductParameters() {
        ObjectNode in = PolicyRagUtil.JSON.createObjectNode();
        in.put("preview", true);
        in.put("question", "最晚什么时候能投保");
        ObjectNode ctx = in.putObject("context");
        ctx.put("source", "PREVIEW");
        ctx.put("flightStatus", "SCHEDULED");
        ctx.put("departureUtc", "2026-12-30T19:00:00Z");
        ObjectNode result = service.answer(in, searchRows(get("STD-1.0-2")), (q, r, cfg, c) -> null);
        assertTrue(result.path("context").asText().contains("2026/12/31 01:00:00"));
    }

    @Test
    void generatedParaphraseIsAcceptedOnlyWithAllowedCitations() {
        Function<List<String>, ObjectNode> ask = citations -> service.answer(input(PRODUCT, "保费多少钱"),
                searchRows(get("STD-1.0-1")), (q, r, cfg, c) -> {
                    ObjectNode generated = PolicyRagUtil.JSON.createObjectNode();
                    generated.put("answer", "这款保险每份收取20元保费。");
                    generated.put("direction", "REFERENCE");
                    generated.putNull("amount");
                    ArrayNode list = generated.putArray("citations");
                    citations.forEach(list::add);
                    return generated;
                });
        assertEquals("GROUNDED_GENERATION", ask.apply(List.of("STD-1.0-1")).path("mode").asText());
        assertEquals("CITED_EXTRACT", ask.apply(List.of("STD-1.0-7")).path("mode").asText());
    }

    @Test
    void chatRequestSendsFilteredClausesWithoutIdentity() throws Exception {
        List<Map<String, String>> received = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/v1/chat/completions", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> record = new LinkedHashMap<>();
                record.put("url", exchange.getRequestURI().getPath());
                record.put("key", exchange.getRequestHeaders().getFirst("Authorization"));
                record.put("data", body);
                received.add(record);
                ObjectNode content = PolicyRagUtil.JSON.createObjectNode();
                content.put("answer", "这份保险的保费为20元。");
                content.putArray("citations").add("STD-1.0-1");
                content.put("direction", "REFERENCE");
                content.putNull("amount");
                ObjectNode message = PolicyRagUtil.JSON.createObjectNode();
                message.put("content", PolicyRagUtil.json(content));
                ObjectNode choice = PolicyRagUtil.JSON.createObjectNode();
                choice.set("message", message);
                ObjectNode root = PolicyRagUtil.JSON.createObjectNode();
                root.putArray("choices").add(choice);
                byte[] response = PolicyRagUtil.json(root).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.start();
            int port = server.getAddress().getPort();
            PolicyRagSettings cfg = PolicyRagSettings.fromMap(Map.of(
                    "POLICY_CHAT_BASE_URL", "http://127.0.0.1:" + port + "/v1",
                    "POLICY_CHAT_MODEL", "unit-chat",
                    "POLICY_CHAT_API_KEY", "unit-key"));
            PolicyAnswerService configured = new PolicyAnswerService(CATALOG, cfg, null, null);
            ObjectNode in = input(PRODUCT, "保费多少钱");
            in.put("passengerId", "private-marker");
            ObjectNode ctx = in.putObject("context");
            ctx.put("source", "POLICY");
            ctx.put("flightStatus", "SCHEDULED");
            ctx.put("walletId", "private-marker");
            ObjectNode result = configured.answer(in, searchRows(get("STD-1.0-1")),
                    new OpenAiPolicyGenerator());
            assertEquals("GROUNDED_GENERATION", result.path("mode").asText());
            assertEquals(1, received.size());
            assertEquals("/v1/chat/completions", received.get(0).get("url"));
            assertEquals("Bearer unit-key", received.get(0).get("key"));
            JsonNode requestData = PolicyRagUtil.JSON.readTree(received.get(0).get("data"));
            assertEquals("unit-chat", requestData.path("model").asText());
            assertFalse(received.get(0).get("data").contains("private-marker"));
            assertFalse(received.get(0).get("data").contains("unit-key"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mixedScopeRetrievesPublicAndPolicyEvidenceSeparately() {
        PolicySearch fake = (text, product, scope, cfg, strategy, limit) ->
                "sim".equals(scope) ? rows(TERMS) : rows(get("CN-03"));
        ObjectNode result = service.answer(input(PRODUCT, "中国规定和标准版延误门槛有何不同"), fake,
                (q, r, cfg, c) -> null);
        assertEquals(List.of("CN-03", "STD-1.0-3"), citationIds(result));
        assertTrue(result.path("answer").asText().contains("超过15分钟"));
        assertTrue(result.path("answer").asText().contains("120分钟"));
    }

    @Test
    void weaklyRelatedCandidatesAreRefusedWithoutCallingModel() {
        int[] calls = {0};
        PolicySearch fake = searchRows(List.of(new PolicyRagRow(get("STD-1.0-6"), 0.5, 0.82, 0.2)));
        for (String question : List.of("怎么做红烧肉", "今天中午吃什么", "一加一等于多少")) {
            ObjectNode result = service.answer(input(PRODUCT, question), fake, (q, r, cfg, c) -> {
                calls[0]++;
                return null;
            });
            assertEquals("NO_EVIDENCE", result.path("mode").asText(), question);
            assertEquals(0, result.path("citations").size());
        }
        assertEquals(0, calls[0]);
    }

    @Test
    void untaggedPhrasingNeedsHighSimilarityAndLexicalSupport() {
        BiFunction<Double, Double, ObjectNode> run = (similarity, lexical) -> service.answer(
                input(PRODUCT, "这款要交几块钱"),
                searchRows(List.of(new PolicyRagRow(get("STD-1.0-1"), 0.5, similarity, lexical))),
                (q, r, cfg, c) -> null);
        assertEquals("STD-1.0-1", run.apply(0.94, 0.7).at("/citations/0/id").asText());
        assertEquals("NO_EVIDENCE", run.apply(0.94, 0.0).path("mode").asText());
        assertEquals("NO_EVIDENCE", run.apply(0.82, 0.7).path("mode").asText());
    }

    @Test
    void citationsCannotSwapPremiumAndPayoutAmounts() {
        var premium = get("STD-1.0-1");
        ObjectNode data = PolicyRagUtil.JSON.createObjectNode();
        data.put("answer", "保费为200元，到达延误满120分钟时可赔20元。");
        data.put("direction", "REFERENCE");
        data.putNull("amount");
        ArrayNode citations = data.putArray("citations");
        citations.add(premium.id());
        citations.add(TERMS.id());
        assertFalse(service.validate(data, rows(premium, TERMS), null, PRODUCT));
        ObjectNode good = data.deepCopy();
        good.put("answer", "保费为20元，到达延误满120分钟时可赔200元。");
        assertTrue(service.validate(good, rows(premium, TERMS), null, PRODUCT));
        ObjectNode third = PolicyRagUtil.JSON.createObjectNode();
        third.put("answer", "到达延误150分钟，已达到150分钟的门槛，可获赔200元。");
        third.put("direction", "PAY");
        third.put("amount", "200.00");
        third.putArray("citations").add(TERMS.id());
        assertFalse(service.validate(third, rows(TERMS), PolicyAnswerService.trialFor(150, PRODUCT), PRODUCT));
    }

    @Test
    void boundaryAndNegationCannotReplaceServerTrial() {
        String[][] cases = {
                {"119", "到达延误119分钟，未达到120分钟门槛，但仍可理赔。"},
                {"119", "到达延误119分钟，不赔付的说法不正确，依然可以申请理赔。"},
                {"119", "到达延误119分钟，未达到120分钟门槛，并非不能获赔。"},
                {"120", "到达延误120分钟，可获赔200元，不过不会支付。"},
                {"120", "到达延误120分钟，虽可获赔200元，实际拒绝理赔。"}};
        int[] calls = {0};
        for (String[] item : cases) {
            int minutes = Integer.parseInt(item[0]);
            ObjectNode trial = PolicyAnswerService.trialFor(minutes, PRODUCT);
            ObjectNode forged = PolicyRagUtil.JSON.createObjectNode();
            forged.put("answer", item[1]);
            forged.put("direction", trial.get("direction").asText());
            forged.put("amount", trial.get("payoutAmount").asText());
            forged.putArray("citations").add(TERMS.id());
            ObjectNode result = service.answer(input(PRODUCT, "到达延误" + minutes + "分钟赔吗"), searchRows(TERMS),
                    (q, r, cfg, c) -> {
                        calls[0]++;
                        return forged;
                    });
            assertEquals("CITED_EXTRACT", result.path("mode").asText());
            assertEquals(minutes == 119
                            ? "按保障期内正常到达计算，延误119分钟未达到120分钟门槛，不赔付。"
                            : "按保障期内正常到达计算，延误120分钟达到120分钟门槛，赔付200元。",
                    result.path("answer").asText());
            assertEquals(trial, result.get("trial"));
            assertEquals(TERMS.id(), result.at("/citations/0/id").asText());
        }
        assertEquals(0, calls[0]);
    }

    @Test
    void ownedPolicyTrialUsesActualEventNotModel() {
        int[] calls = {0};
        for (int minutes : new int[]{119, 120}) {
            ObjectNode in = input(PRODUCT, "我的保单这班能赔吗");
            ObjectNode ctx = in.putObject("context");
            ctx.put("source", "POLICY");
            ctx.put("policyStatus", "ACTIVE");
            ctx.put("flightStatus", "ARRIVED");
            ctx.put("coveredEvent", true);
            ctx.put("arrivalDelayMinutes", minutes);
            ObjectNode result = service.answer(in, searchRows(TERMS), (q, r, cfg, c) -> {
                calls[0]++;
                return null;
            });
            assertEquals(minutes == 119 ? "NO_PAY" : "PAY", result.at("/trial/direction").asText());
            assertEquals(minutes == 119 ? "0.00" : "200.00", result.at("/trial/payoutAmount").asText());
        }
        assertEquals(0, calls[0]);
    }

    @Test
    void contextAddressingCannotProvideEvidenceForUnrelatedQuestions() {
        int[] calls = {0};
        ObjectNode ctx = PolicyRagUtil.JSON.createObjectNode();
        ctx.put("source", "POLICY");
        ctx.put("policyStatus", "ACTIVE");
        ctx.put("flightStatus", "SCHEDULED");
        PolicySearch fake = searchRows(List.of(new PolicyRagRow(TERMS, 0.5, 0.97, 4.0)));
        for (String question : List.of("这班怎么做红烧肉", "我的保单推荐一部电影", "这班航班今天吃什么",
                "我的航班一加一等于几", "这张保单", "我的保单和这班航班", "本次帮我写一首诗", "当前航班怎么修电脑")) {
            ObjectNode result = service.answer(withContext(input(PRODUCT, question), ctx), fake, (q, r, cfg, c) -> {
                calls[0]++;
                return null;
            });
            assertEquals("NO_EVIDENCE", result.path("mode").asText(), question);
            assertEquals(0, result.path("citations").size(), question);
            assertFalse(result.has("context"), question);
        }
        assertEquals(0, calls[0]);
        assertEquals(TERMS.id(), service.answer(withContext(input(PRODUCT, "我的保单这班能赔吗"), ctx), fake,
                (q, r, cfg, c) -> null).at("/citations/0/id").asText());
        assertEquals(TERMS.id(), service.answer(withContext(input(PRODUCT, "这班的延误门槛是多少"), ctx), fake,
                (q, r, cfg, c) -> null).at("/citations/0/id").asText());
    }

    @Test
    void hybridSearchMergesRoutesAndVerifiesDigest() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> receivedPaths = new ArrayList<>();
        List<String> batchBodies = new ArrayList<>();
        PolicyRagSettings[] holder = new PolicyRagSettings[1];
        PolicyPieces.Piece[] target = new PolicyPieces.Piece[1];
        try {
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                receivedPaths.add(path);
                ObjectNode response = PolicyRagUtil.JSON.createObjectNode();
                if (path.equals("/v1/embeddings")) {
                    ObjectNode row = PolicyRagUtil.JSON.createObjectNode();
                    row.put("index", 0);
                    row.putArray("embedding").add(0.5).add(0.5);
                    response.putArray("data").add(row);
                } else {
                    batchBodies.add(body);
                    PolicyPieces.Piece piece = target[0];
                    ObjectNode semanticPoint = PolicyRagUtil.JSON.createObjectNode();
                    semanticPoint.put("id", piece.id());
                    semanticPoint.put("score", 0.9);
                    semanticPoint.putObject("payload").put("digest", piece.digest());
                    ObjectNode wrongPayload = PolicyRagUtil.JSON.createObjectNode();
                    wrongPayload.put("id", PolicyPieces.pieces(
                            CATALOG.eligible(PRODUCT, "sim"), holder[0].fingerprint()).get(0).id());
                    wrongPayload.put("score", 0.8);
                    wrongPayload.putObject("payload").put("digest", "wrong");
                    ObjectNode sparsePoint = PolicyRagUtil.JSON.createObjectNode();
                    sparsePoint.put("id", piece.id());
                    sparsePoint.put("score", 3.2);
                    sparsePoint.putObject("payload").put("digest", piece.digest());
                    ArrayNode result = response.putArray("result");
                    result.addObject().putArray("points").add(semanticPoint).add(wrongPayload);
                    result.addObject().putArray("points").add(sparsePoint);
                }
                byte[] bytes = PolicyRagUtil.json(response).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("content-type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PolicyRagSettings cfg = PolicyRagSettings.fromMap(Map.of(
                    "POLICY_QDRANT_URL", base, "POLICY_QDRANT_COLLECTION", "s103_policy_v2",
                    "POLICY_EMBEDDING_BASE_URL", base + "/v1", "POLICY_EMBEDDING_MODEL", "unit-embed"));
            holder[0] = cfg;
            target[0] = PolicyPieces.pieces(CATALOG.eligible(PRODUCT, "sim"), cfg.fingerprint()).stream()
                    .filter(p -> p.entry().id().equals("STD-1.0-3")).findFirst().orElseThrow();
            List<PolicyRagRow> results = new PolicyRagQdrantSearch(CATALOG)
                    .search("到达延误120分钟赔吗", PRODUCT, "sim", cfg, "hybrid", 5);
            assertEquals(List.of("/v1/embeddings", "/collections/s103_policy_v2/points/query/batch"), receivedPaths);
            assertEquals(1, results.size());
            PolicyRagRow row = results.get(0);
            assertEquals("STD-1.0-3", row.id());
            assertEquals(0.9, row.similarity());
            assertEquals(3.2, row.lexical());
            assertEquals(2.0 / 61, row.score(), 1e-12);
            JsonNode batch = PolicyRagUtil.JSON.readTree(batchBodies.get(0));
            assertEquals("semantic", batch.at("/searches/0/using").asText());
            assertEquals("bm25", batch.at("/searches/1/using").asText());
            assertEquals(cfg.fingerprint(), batch.at("/searches/0/filter/must/1/match/value").asText());
            assertEquals("SIM", batch.at("/searches/0/filter/must/0/must/0/match/value").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invalidRagSettingsDegradeInsteadOfBlockingStartup() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("POLICY_QDRANT_URL", "http://remote.example.com");
        environment.setProperty("POLICY_EMBEDDING_BASE_URL", "https://embed.example.com/v1");
        environment.setProperty("POLICY_EMBEDDING_MODEL", "unit-embed");
        PolicyQuestionService questions = new PolicyQuestionService(environment);
        assertFalse(questions.configured());
        assertFalse(questions.chatConfigured());
        assertEquals(25, questions.clauseCount());
        com.flightdelayinsurance.common.exception.BusinessException error = assertThrows(
                com.flightdelayinsurance.common.exception.BusinessException.class,
                () -> questions.ask(json("{}")));
        assertEquals("条款服务暂不可用，仍可查看保单快照", error.getMessage());
    }
}
