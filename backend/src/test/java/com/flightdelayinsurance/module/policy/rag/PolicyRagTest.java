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
    private final PolicyAnswerService service = new PolicyAnswerService(CATALOG, EMPTY, null);
    private PolicyAgent session(ObjectNode in) {
        return new PolicyAgent(in,PRODUCT,CATALOG,new KnowledgeSession(CATALOG,EMPTY,searchRows(TERMS,get("STD-1.0-1"))),
                service,null,ignored->{});
    }

    @Test void toolDurationsAreExact() {
        var agent=session(input(PRODUCT,"测试"));
        var args=PolicyRagUtil.JSON.createObjectNode().put("event","ARRIVAL").put("hours","1").put("minutes","59");
        assertEquals("NO_PAY",agent.tools.execute("calculate_payout",args).at("/trial/direction").asText());
        assertEquals("200.00",agent.tools.execute("calculate_payout",args.put("minutes","60")).at("/trial/payoutAmount").asText());
        assertEquals(90,agent.tools.execute("calculate_payout",args.put("minutes","0").put("hours","1.5")).at("/trial/arrivalDelayMinutes").asInt());
        for (String v:List.of("-1","0.5","2880","actual","1e40"))
            assertThrows(com.flightdelayinsurance.common.exception.BusinessException.class,
                    ()->agent.tools.execute("calculate_payout",args.put("hours","0").put("minutes",v)));
    }

    @Test void verifiedClaimAndLedger() {
        var in=input(PRODUCT,"测试");
        in.putObject("context").put("source","POLICY");
        var claim=in.putObject("claim").put("claimStatus","PAID").put("amount","200.00").put("credited","100.00");
        var args=PolicyRagUtil.JSON.createObjectNode();
        assertTrue(session(in).tools.execute("claim_record",args).path("answer").asText().contains("尚未核实"));
        claim.put("credited","200.00").put("reasonCode","CANCELLATION");
        var result=session(in).tools.execute("claim_record",args);
        assertTrue(result.path("answer").asText().contains("200.00"));
        assertEquals("STD-1.0-4",result.at("/citations/0/id").asText());
        claim.put("claimStatus","REJECTED");
        assertTrue(session(in).tools.execute("claim_record",args).path("answer").asText().contains("拒赔"));
    }

    @Test void noIdentityOverride() {
        var in=input(PRODUCT,"测试");
        assertFalse(session(in).tools.has("execute_sql"));
        assertFalse(session(in).tools.has("claim_record"));
        in.putObject("context").put("source","POLICY");
        assertThrows(com.flightdelayinsurance.common.exception.BusinessException.class,()->session(in).tools.execute(
                "claim_record",PolicyRagUtil.JSON.createObjectNode().put("passengerId","1")));
    }

    @Test void onlyArrivalCanBePriced() {
        var agent=session(input(PRODUCT,"测试"));
        for (String event:List.of("DEPARTURE","CANCEL","DIVERT","CONFLICT","UNKNOWN")) {
            var args=PolicyRagUtil.JSON.createObjectNode().put("event",event).put("minutes","120");
            assertThrows(com.flightdelayinsurance.common.exception.BusinessException.class,
                    ()->agent.tools.execute("calculate_payout",args));
        }
    }

    @Test void actualEventNeedsCoverage() {
        var in=input(PRODUCT,"测试");
        var ctx=in.putObject("context").put("source","POLICY").put("flightStatus","ARRIVED")
                .put("arrivalDelayMinutes",127).put("policyStatus","EXPIRED").put("coveredEvent",false);
        var args=PolicyRagUtil.JSON.createObjectNode().put("event","ARRIVAL").put("minutes","actual");
        assertThrows(com.flightdelayinsurance.common.exception.BusinessException.class,()->session(in).tools.execute("calculate_payout",args));
        ctx.put("coveredEvent",true);
        var answer=session(in).tools.execute("calculate_payout",args);
        assertEquals("PAY",answer.at("/trial/direction").asText());
        assertTrue(answer.path("context").asText().contains("127分钟"));
    }

    @Test void currentContextUsesBusinessClock() {
        var in=input(PRODUCT,"测试");
        in.putObject("context").put("source","PRODUCT").put("flightStatus","SCHEDULED")
                .put("departureUtc","2025-12-01T08:00:00Z");
        assertTrue(session(in).tools.execute("current_context",PolicyRagUtil.JSON.createObjectNode())
                .path("context").asText().contains("14:00:00"));
    }

    @Test void onlyRetrievedReviewedVersionCanBeCited() {
        var k=new KnowledgeSession(CATALOG,EMPTY,searchRows(TERMS,get("PLUS-1.0-3")));
        var tools=new com.flightdelayinsurance.module.ai.ToolRegistry(ignored->{});
        k.register(tools,"STD");
        var ids=PolicyRagUtil.JSON.createArrayNode().add(TERMS.id());
        assertTrue(k.selected(ids).isEmpty());
        tools.execute("search_knowledge",PolicyRagUtil.JSON.createObjectNode().put("query","航班晚到"));
        assertEquals(1,k.selected(ids).size());
        assertTrue(k.selected(ids.add("PLUS-1.0-3")).isEmpty());
        assertTrue(k.selected(ids.add("unknown")).isEmpty());
    }

    @Test void plainRepliesNeedNoToolOrLabel() {
        var agent=session(input(PRODUCT,"测试"));
        var result=agent.run(List.of(),messages->{
            var reply=PolicyRagUtil.JSON.createObjectNode();
            reply.putArray("choices").addObject().putObject("message").put("content","很高兴见到你！");
            return reply;
        });
        assertEquals("很高兴见到你！",result.path("answer").asText());
        assertTrue(result.path("citations").isEmpty());
    }

    @Test void modelSelectsToolAndCannotChangePayoutOrSeeIdentifiers() {
        var in=input(PRODUCT,"是否触发保障").put("passengerId","private-id");
        var agent=session(in);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var reply=agent.run(List.of("先前问题"),messages->{
            assertFalse(messages.toString().contains("private-id"));
            var result=PolicyRagUtil.JSON.createObjectNode();
            var msg=result.putArray("choices").addObject().putObject("message").put("role","assistant");
            if (calls.getAndIncrement()==0) {
                var fn=msg.putArray("tool_calls").addObject().put("id","a").putObject("function");
                fn.put("name","calculate_payout").put("arguments",PolicyRagUtil.JSON.createObjectNode().put("event","ARRIVAL").put("hours","2").toString());
            } else {
                assertEquals("tool",messages.getLast().path("role").asText());
                msg.put("content",PolicyRagUtil.JSON.createObjectNode().put("answer","999元").toString());
            }
            return result;
        });
        assertEquals(2,calls.get());
        assertFalse(reply.toString().contains("999元"));
        assertEquals("200.00",reply.at("/trial/payoutAmount").asText());
    }

    @Test void unsupportedAmountGetsOneChanceToRepair() {
        var agent=session(input(PRODUCT,"测试"));
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var answer=agent.run(List.of(),messages->{
            var result=PolicyRagUtil.JSON.createObjectNode();
            result.putArray("choices").addObject().putObject("message").put("content",
                    calls.incrementAndGet()==1?"已到账200元":"请先选择要核对的保单。");
            return result;
        });
        assertEquals(2,calls.get());
        assertEquals("请先选择要核对的保单。",answer.path("answer").asText());
    }

    @Test void noToolCannotInventReferences() {
        var agent=session(input(PRODUCT,"测试"));
        var answer=agent.run(List.of(),messages->{
            var result=PolicyRagUtil.JSON.createObjectNode();
            var content=PolicyRagUtil.JSON.createObjectNode().put("answer","免保费");
            content.putArray("citations").add(TERMS.id());
            result.putArray("choices").addObject().putObject("message").put("content",content.toString());
            return result;
        });
        assertEquals("NO_EVIDENCE",answer.path("mode").asText());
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
            assertFalse(service.validate(forged,rows(TERMS),trial,PRODUCT));
        }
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
