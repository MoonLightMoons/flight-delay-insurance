package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全量重建回归：内存版 Qdrant 模拟建集合、写入、滚动核对与别名切换，
 * 覆盖“校验失败不影响线上集合”“新旧集合切换”“历史物理集合迁移”三条关键路径。
 */
class PolicyRagRebuildTest {
    private static final PolicyClauseCatalog CATALOG = PolicyClauseCatalog.defaultCatalog();
    private static final int DIMENSION = 128;
    private final Map<String, Map<String, Map<String, Object>>> collections = new ConcurrentHashMap<>();
    private final Map<String, Integer> sizes = new ConcurrentHashMap<>();
    private final Map<String, String> aliases = new ConcurrentHashMap<>();
    private final java.util.Set<String> deletes = ConcurrentHashMap.newKeySet();
    private volatile boolean loseOnePoint;
    private volatile boolean failCreate;
    private volatile boolean failAfterSwap, rejectSwap, concurrentSwitch, referenceCandidate;
    private HttpServer server;
    private PolicyRagSettings cfg;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        cfg = PolicyRagSettings.fromMap(Map.of(
                "POLICY_QDRANT_URL", base,
                "POLICY_QDRANT_COLLECTION", "kb",
                "POLICY_EMBEDDING_BASE_URL", base + "/v1",
                "POLICY_EMBEDDING_MODEL", "unit-embed"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void rebuildWritesStagingThenSwitchesAliasAndKeepsPrevious() {
        seed("kb__old", cfg.fingerprint());
        aliases.put("kb", "kb__old");

        Map<String, Object> report = PolicyRagRebuild.rebuild(cfg, CATALOG, true, "rebuild");

        assertEquals(true, report.get("switched"));
        assertEquals(25, report.get("written"));
        assertEquals(true, report.get("chunksComplete"));
        assertEquals("kb__old", report.get("previousCollection"));
        String staging = String.valueOf(report.get("stagingCollection"));
        assertEquals(staging, aliases.get("kb"));
        assertEquals(staging, report.get("activeCollection"));
        assertEquals(25, collections.get(staging).size());
        // 旧集合保留以便回滚，不会被重建顺手删掉。
        assertTrue(collections.containsKey("kb__old"));
    }

    @Test
    void failedVerificationKeepsLiveCollectionAndDropsStaging() {
        seed("kb__old", cfg.fingerprint());
        aliases.put("kb", "kb__old");
        loseOnePoint = true;

        PolicyRagException error = assertThrows(PolicyRagException.class,
                () -> PolicyRagRebuild.rebuild(cfg, CATALOG, true, "rebuild"));

        assertTrue(error.getMessage().contains("校验未通过"));
        assertEquals("kb__old", aliases.get("kb"));
        assertEquals(25, collections.get("kb__old").size());
        // 未通过校验的暂存集合必须清理，避免留下半成品。
        assertEquals(1, collections.size());
    }

    @Test
    void failedVerificationPreservesReferencedCandidate() {
        referenceCandidate = true;
        loseOnePoint = true;
        assertThrows(PolicyRagException.class, () -> PolicyRagRebuild.rebuild(cfg, CATALOG, true, "rebuild"));
        assertTrue(collections.containsKey(aliases.get("other")));
        assertTrue(deletes.isEmpty());
    }

    @Test
    void dryRunOnlyPlansStagingWithoutTouchingQdrant() {
        seed("kb__old", cfg.fingerprint());
        aliases.put("kb", "kb__old");

        Map<String, Object> report = PolicyRagRebuild.rebuild(cfg, CATALOG, false, "rebuild");

        assertEquals(false, report.get("apply"));
        assertEquals(false, report.get("switched"));
        assertEquals(25, report.get("total"));
        assertEquals("kb__old", aliases.get("kb"));
        assertEquals(1, collections.size());
    }

    @Test
    void legacyPhysicalCollectionRequiresSeparateAlias() {
        seed("kb", cfg.fingerprint());
        PolicyRagException error = assertThrows(PolicyRagException.class,
                () -> PolicyRagRebuild.rebuild(cfg, CATALOG, true, "sync"));
        assertTrue(error.getMessage().contains("新别名"));
        assertEquals(25, collections.get("kb").size());
        assertEquals(1, collections.size());
        assertTrue(aliases.isEmpty());
        assertTrue(deletes.isEmpty());
    }

    @Test
    void firstPublishCreatesAlias() {
        Map<String, Object> report = PolicyRagRebuild.rebuild(cfg, CATALOG, true, "rebuild");
        assertEquals(report.get("activeCollection"), aliases.get("kb"));
        assertEquals(25, collections.get(aliases.get("kb")).size());
    }

    @Test
    void initUsesAliasAndAllowsNextRebuild() {
        PolicyRagCollection.ensure(cfg);
        String initial = aliases.get("kb");
        assertTrue(collections.containsKey(initial));
        Map<String, Object> report = PolicyRagRebuild.rebuild(cfg, CATALOG, true, "rebuild");
        assertEquals(initial, report.get("previousCollection"));
        assertNotEquals(initial, aliases.get("kb"));
    }

    @Test
    void lostResponseAfterSwapKeepsBothCollections() {
        failAfterSwap = true;
        assertUncertainSwitch();
        assertNotEquals("kb__old", aliases.get("kb"));
        assertEquals(25, collections.get(aliases.get("kb")).size());
    }

    @Test
    void rejectedSwapKeepsPreviousAndCandidate() {
        rejectSwap = true;
        assertUncertainSwitch();
        assertEquals("kb__old", aliases.get("kb"));
    }

    private void assertUncertainSwitch() {
        seed("kb__old", cfg.fingerprint());
        aliases.put("kb", "kb__old");
        PolicyRagException error = assertThrows(PolicyRagException.class,
                () -> PolicyRagRebuild.rebuild(cfg, CATALOG, true, "rebuild"));
        assertTrue(error.getMessage().contains("无法确认别名"));
        assertEquals(2, collections.size());
        assertTrue(collections.containsKey("kb__old"));
        assertTrue(deletes.isEmpty());
    }

    @Test
    void concurrentPublicationIsNotOverwritten() {
        seed("kb__old", cfg.fingerprint());
        seed("kb__other", cfg.fingerprint());
        aliases.put("kb", "kb__old");
        concurrentSwitch = true;
        assertThrows(PolicyRagException.class, () -> PolicyRagRebuild.rebuild(cfg, CATALOG, true, "rebuild"));
        assertEquals("kb__other", aliases.get("kb"));
        assertEquals(2, collections.size());
    }

    @Test
    void createConflictDoesNotDeleteCollectionOwnedByAnotherRun() {
        seed("kb__old", cfg.fingerprint());
        aliases.put("kb", "kb__old");
        // 模拟并发的另一次重建已占用同名暂存集合：Qdrant 返回 409。
        failCreate = true;

        assertThrows(PolicyRagException.class, () -> PolicyRagRebuild.rebuild(cfg, CATALOG, true, "rebuild"));

        assertEquals("kb__old", aliases.get("kb"));
        // 本次没有建成暂存集合，就不能替别人删；否则会打断另一路重建。
        assertTrue(deletes.isEmpty(), "未创建的暂存集合不应发出删除请求");
    }

    @Test
    void stagingNameKeepsPrefixAndFitsQdrantLimit() {
        String longName = "k".repeat(64);
        String name = PolicyRagRebuild.stagingName(longName, Instant.parse("2026-12-20T08:00:00Z"));
        assertTrue(name.startsWith("k"));
        assertTrue(name.length() <= PolicyRagRebuild.MAX_NAME);
        assertTrue(name.contains("__20261220t080000_"));
        assertNotEquals(name, PolicyRagRebuild.stagingName(longName, Instant.parse("2026-12-20T08:00:00Z")));
    }

    /** 用当前指纹把 25 个片段预置成“线上已有知识库”。 */
    private void seed(String collection, String profile) {
        Map<String, Map<String, Object>> points = new ConcurrentHashMap<>();
        for (PolicyPieces.Piece piece : PolicyPieces.pieces(CATALOG.entries(), profile)) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("profile", profile);
            payload.put("digest", piece.digest());
            points.put(piece.id(), payload);
        }
        collections.put(collection, points);
        sizes.put(collection, DIMENSION);
    }

    private void handle(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode body = raw.isBlank() ? null : PolicyRagUtil.JSON.readTree(raw);
        JsonNode result = null;
        int status = 200;
        if (path.equals("/v1/embeddings")) {
            // Embedding 接口返回裸对象，没有 result 信封。
            byte[] payload = PolicyRagUtil.json(embeddings(body.path("input").size()))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
            return;
        } else if (path.equals("/aliases") && "GET".equals(method)) {
            ObjectNode node = PolicyRagUtil.JSON.createObjectNode();
            ArrayNode list = node.putArray("aliases");
            aliases.forEach((alias, target) -> list.addObject().put("alias_name", alias)
                    .put("collection_name", target));
            result = node;
        } else if (path.equals("/collections/aliases") && "POST".equals(method)) {
            if (rejectSwap || (aliases.containsKey("kb") && !body.path("actions").get(0).has("delete_alias"))) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            for (JsonNode action : body.path("actions")) {
                if (action.has("create_alias"))
                    aliases.put(action.path("create_alias").path("alias_name").asText(),
                            action.path("create_alias").path("collection_name").asText());
                if (action.has("delete_alias"))
                    aliases.remove(action.path("delete_alias").path("alias_name").asText());
            }
            if (failAfterSwap) {
                exchange.sendResponseHeaders(504, -1);
                exchange.close();
                return;
            }
            result = PolicyRagUtil.JSON.getNodeFactory().booleanNode(true);
        } else if (path.startsWith("/collections/")) {
            String[] parts = path.substring("/collections/".length()).split("/");
            String name = parts[0];
            if (parts.length == 1 && "PUT".equals(method)) {
                if (failCreate || collections.containsKey(name)) {
                    // 与真实 Qdrant 一致：同名集合已存在时返回 409，不覆盖。
                    status = 409;
                    result = null;
                } else {
                    if (referenceCandidate) aliases.put("other", name);
                    if (concurrentSwitch) aliases.put("kb", "kb__other");
                    collections.put(name, new ConcurrentHashMap<>());
                    sizes.put(name, body.path("vectors").path("semantic").path("size").asInt(DIMENSION));
                    result = PolicyRagUtil.JSON.getNodeFactory().booleanNode(true);
                }
            } else if (parts.length == 1 && "GET".equals(method)) {
                if (!collections.containsKey(name)) {
                    status = 404;
                    result = null;
                } else {
                    result = info(name);
                }
            } else if (parts.length == 1 && "DELETE".equals(method)) {
                deletes.add(name);
                collections.remove(name);
                sizes.remove(name);
                result = PolicyRagUtil.JSON.getNodeFactory().booleanNode(true);
            } else if (parts[1].equals("index")) {
                result = PolicyRagUtil.JSON.getNodeFactory().booleanNode(true);
            } else if (parts[1].equals("points") && "PUT".equals(method)) {
                Map<String, Map<String, Object>> points = collections.get(name);
                ArrayNode incoming = (ArrayNode) body.path("points");
                for (int i = 0; i < incoming.size(); i++) {
                    if (loseOnePoint && i == incoming.size() - 1) continue;
                    JsonNode point = incoming.get(i);
                    points.put(point.path("id").asText(), Map.of(
                            "profile", point.path("payload").path("profile").asText(""),
                            "digest", point.path("payload").path("digest").asText("")));
                }
                result = PolicyRagUtil.JSON.createObjectNode().put("status", "completed");
            } else if (parts[1].equals("points") && "POST".equals(method)) {
                ObjectNode node = PolicyRagUtil.JSON.createObjectNode();
                ArrayNode list = node.putArray("points");
                collections.get(name).forEach((id, payload) -> {
                    ObjectNode point = list.addObject();
                    point.put("id", id);
                    ObjectNode stored = point.putObject("payload");
                    payload.forEach((key, value) -> stored.put(key, String.valueOf(value)));
                });
                node.putNull("next_page_offset");
                result = node;
            }
        }
        ObjectNode response = PolicyRagUtil.JSON.createObjectNode();
        if (status == 404) {
            response.putObject("status").put("error", "Not found: Collection `" + path + "` doesn't exist!");
        } else if (status == 409) {
            response.putObject("status").put("error", "Wrong input: Collection already exists!");
        } else {
            response.set("result", result == null ? PolicyRagUtil.JSON.nullNode() : result);
            response.put("status", "ok");
        }
        byte[] bytes = PolicyRagUtil.json(response).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("content-type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private JsonNode info(String name) {
        ObjectNode node = PolicyRagUtil.JSON.createObjectNode();
        node.put("status", "green");
        node.put("points_count", collections.get(name).size());
        ObjectNode params = node.putObject("config").putObject("params");
        ObjectNode dense = params.putObject("vectors").putObject(PolicyRagCollection.DENSE);
        dense.put("size", sizes.getOrDefault(name, DIMENSION));
        dense.put("distance", PolicyRagCollection.DISTANCE);
        params.putObject("sparse_vectors").putObject(PolicyRagCollection.SPARSE)
                .put("modifier", PolicyRagCollection.SPARSE_MODIFIER);
        ObjectNode schema = node.putObject("payload_schema");
        List<String> fields = new ArrayList<>(PolicyRagCollection.KEYWORD_FIELDS);
        fields.addAll(PolicyRagCollection.INTEGER_FIELDS);
        fields.forEach(field -> schema.putObject(field));
        return node;
    }

    private JsonNode embeddings(int count) {
        ObjectNode node = PolicyRagUtil.JSON.createObjectNode();
        ArrayNode data = node.putArray("data");
        for (int index = 0; index < count; index++) {
            ObjectNode row = data.addObject();
            row.put("index", index);
            ArrayNode vector = row.putArray("embedding");
            for (int i = 0; i < DIMENSION; i++) vector.add(0.01);
        }
        return node;
    }
}
