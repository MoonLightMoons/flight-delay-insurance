package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 团队 Qdrant 集合的创建、结构核对与运行状态汇总。
 * 集合使用命名向量 semantic（余弦）与稀疏向量 bm25（IDF），并为检索过滤字段建 payload 索引。
 */
public final class PolicyRagCollection {
    static final String DENSE = "semantic";
    static final String SPARSE = "bm25";
    /** 集合必须与写入端保持一致的固定结构，缺失或换型都要在建库阶段直接报错。 */
    static final String DISTANCE = "Cosine";
    static final String SPARSE_MODIFIER = "idf";
    static final List<String> KEYWORD_FIELDS = List.of("kind", "productCode", "version", "profile", "source");
    static final List<String> INTEGER_FIELDS = List.of("part");
    static final String PROBE_TEXT = "航延险条款向量维度探测";

    public record Info(boolean exists, Integer size, String distance, String sparse, Long points, String status,
            Set<String> indexes) {
    }

    private PolicyRagCollection() {
    }

    /** 读取集合元数据；集合不存在时返回 exists=false，不创建任何对象。 */
    public static Info inspect(PolicyRagSettings cfg) {
        JsonNode result;
        try {
            result = PolicyRagQdrant.call(cfg, false, "", null, "GET");
        } catch (PolicyRagException e) {
            if (e.status() != null && e.status() == 404) return new Info(false, null, null, null, null, null, Set.of());
            throw e;
        }
        return parse(result);
    }

    static Info parse(JsonNode result) {
        if (result == null || result.isNull()) return new Info(false, null, null, null, null, null, Set.of());
        JsonNode dense = result.path("config").path("params").path("vectors").path(DENSE);
        Integer size = dense.path("size").isIntegralNumber() ? dense.path("size").asInt() : null;
        String distance = dense.path("distance").isTextual() ? dense.path("distance").asText() : null;
        String sparse = result.path("config").path("params").path("sparse_vectors").path(SPARSE)
                .path("modifier").asText(null);
        Long points = result.path("points_count").isIntegralNumber() ? result.path("points_count").asLong() : null;
        String status = result.path("status").isTextual() ? result.path("status").asText() : null;
        Set<String> indexes = new LinkedHashSet<>();
        result.path("payload_schema").fieldNames().forEachRemaining(indexes::add);
        return new Info(true, size, distance, sparse, points, status, indexes);
    }

    /** 集合缺失时按当前 Embedding 维度创建，已存在时先核对结构再补齐缺失的索引。 */
    public static Info ensure(PolicyRagSettings cfg) {
        Info current = inspect(cfg);
        if (!current.exists()) {
            int size = probeDimension(cfg);
            create(cfg, size);
            return inspect(cfg);
        }
        if (current.size() == null)
            throw new PolicyRagException("集合缺少 " + DENSE + " 命名向量，请使用独立的投保知识库集合");
        requireCompatible(current);
        ensureIndexes(cfg, current.indexes());
        return current;
    }

    /** 结构与写入端保持一致才允许继续发布，避免“能建集合但检索结果异常”。 */
    static void requireCompatible(Info info) {
        if (!DISTANCE.equals(info.distance()))
            throw new PolicyRagException("集合距离类型为 " + info.distance() + "，需要 " + DISTANCE
                    + "，请使用独立的投保知识库集合");
        if (!SPARSE_MODIFIER.equals(info.sparse()))
            throw new PolicyRagException("集合缺少 " + SPARSE + " 稀疏向量（" + SPARSE_MODIFIER + "），请重建集合");
    }

    /** 创建集合与索引；调用方已确认集合不存在并拿到向量维度。 */
    static int create(PolicyRagSettings cfg, int size) {
        PolicyRagQdrant.call(cfg, true, "", createBody(size), "PUT");
        for (String field : KEYWORD_FIELDS) createIndex(cfg, field, false);
        for (String field : INTEGER_FIELDS) createIndex(cfg, field, true);
        return size;
    }

    static void ensureIndexes(PolicyRagSettings cfg, Set<String> existing) {
        for (String field : KEYWORD_FIELDS)
            if (!existing.contains(field)) createIndex(cfg, field, false);
        for (String field : INTEGER_FIELDS)
            if (!existing.contains(field)) createIndex(cfg, field, true);
    }

    static ObjectNode createBody(int size) {
        if (size < 64 || size > 8192) throw new PolicyRagException("向量维度异常：" + size);
        ObjectNode body = PolicyRagUtil.JSON.createObjectNode();
        ObjectNode dense = body.putObject("vectors").putObject(DENSE);
        dense.put("size", size);
        dense.put("distance", "Cosine");
        ObjectNode hnsw = dense.putObject("hnsw_config");
        hnsw.put("m", 16);
        hnsw.put("ef_construct", 128);
        body.putObject("sparse_vectors").putObject(SPARSE).put("modifier", "idf");
        body.put("on_disk_payload", true);
        return body;
    }

    static ObjectNode indexBody(String field, boolean integer) {
        ObjectNode body = PolicyRagUtil.JSON.createObjectNode();
        body.put("field_name", field);
        body.put("field_schema", integer ? "integer" : "keyword");
        return body;
    }

    static int probeDimension(PolicyRagSettings cfg) {
        List<List<Double>> vectors = PolicyRagHttp.embed(List.of(PROBE_TEXT), cfg, false);
        if (vectors.isEmpty() || vectors.get(0).isEmpty()) throw new PolicyRagException("Embedding 未返回向量");
        int size = vectors.get(0).size();
        if (size < 64 || size > 8192) throw new PolicyRagException("向量维度异常：" + size);
        return size;
    }

    /** 汇总部署与运行状态；任何外部失败都记录在 error 字段，不向调用方抛出。 */
    public static ObjectNode status(PolicyRagSettings cfg, PolicyClauseCatalog catalog) {
        ObjectNode out = PolicyRagUtil.JSON.createObjectNode();
        out.put("configured", cfg.configured());
        out.put("chatConfigured", cfg.chatConfigured());
        out.put("collection", cfg.collection());
        out.put("embeddingModel", cfg.embedding() == null ? null : cfg.embedding().model());
        out.put("chatModel", cfg.chat() == null ? null : cfg.chat().model());
        out.put("profile", cfg.fingerprint());
        out.put("minSimilarity", cfg.minSimilarity());
        out.put("strongSimilarity", cfg.strongSimilarity());
        out.put("clauseCount", catalog.entries().size());
        out.put("chunkCount", chunkCount(cfg, catalog));
        out.put("checkedAt", Instant.now().toString());
        if (!cfg.configured()) {
            out.put("reachable", false);
            out.put("ready", false);
            ArrayNode missing = out.putArray("missingConfig");
            cfg.missing().forEach(missing::add);
            out.put("error", "缺少配置：" + String.join("、", cfg.missing()));
            return out;
        }
        try {
            Info info = inspect(cfg);
            out.put("reachable", true);
            out.put("exists", info.exists());
            if (info.exists()) {
                int dimension = probeDimension(cfg);
                out.put("vectorSize", info.size());
                out.put("distance", info.distance());
                out.put("sparseVector", info.sparse());
                out.put("pointsCount", info.points());
                out.put("collectionStatus", info.status());
                ArrayNode indexes = out.putArray("payloadIndexes");
                new ArrayList<>(info.indexes()).stream().sorted().forEach(indexes::add);
                boolean dimensionMatches = info.size() != null && info.size() == dimension;
                boolean distanceOk = DISTANCE.equals(info.distance());
                boolean sparseOk = SPARSE_MODIFIER.equals(info.sparse());
                boolean indexesComplete = info.indexes().containsAll(KEYWORD_FIELDS)
                        && info.indexes().containsAll(INTEGER_FIELDS);
                String stored = sampleProfile(cfg);
                boolean fingerprintMatches = cfg.fingerprint().equals(stored);
                out.put("embeddingDimension", dimension);
                out.put("dimensionMatches", dimensionMatches);
                out.put("distanceOk", distanceOk);
                out.put("sparseOk", sparseOk);
                out.put("indexesComplete", indexesComplete);
                out.put("expectedFingerprint", cfg.fingerprint());
                out.put("collectionFingerprint", stored);
                out.put("fingerprintMatches", fingerprintMatches);
                boolean ready = ready(info, dimension, stored, cfg.fingerprint());
                out.put("ready", ready);
                if (!ready) out.put("error", readinessError(info, dimensionMatches, distanceOk, sparseOk,
                        indexesComplete, fingerprintMatches));
            } else {
                out.put("ready", false);
                out.put("error", "集合不存在，请先执行 --policy.rag.command=init");
            }
        } catch (RuntimeException e) {
            out.put("reachable", false);
            out.put("ready", false);
            out.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        return out;
    }

    private static void createIndex(PolicyRagSettings cfg, String field, boolean integer) {
        PolicyRagQdrant.call(cfg, true, "/index?wait=true", indexBody(field, integer), "PUT");
    }

    /** 抽样读取一个点的 payload.profile，用于比对当前 Embedding 模型与分块前缀的指纹。 */
    static String sampleProfile(PolicyRagSettings cfg) {
        ObjectNode body = PolicyRagUtil.JSON.createObjectNode();
        body.put("limit", 1);
        body.putArray("with_payload").add("profile");
        body.put("with_vector", false);
        JsonNode result = PolicyRagQdrant.call(cfg, false, "/points/scroll", body, "POST");
        JsonNode points = result == null ? null : result.path("points");
        if (points == null || !points.isArray() || points.isEmpty()) return null;
        String profile = points.get(0).path("payload").path("profile").asText("");
        return profile.isBlank() ? null : profile;
    }

    static boolean fingerprintMatches(PolicyRagSettings cfg) {
        return cfg.fingerprint().equals(sampleProfile(cfg));
    }

    /** 就绪判定：结构、维度、指纹与可检索片段全部满足；status 与回归测试共用同一套口径。 */
    static boolean ready(Info info, int dimension, String stored, String expected) {
        return info.exists() && info.points() != null && info.points() > 0
                && info.size() != null && info.size() == dimension
                && DISTANCE.equals(info.distance()) && SPARSE_MODIFIER.equals(info.sparse())
                && info.indexes().containsAll(KEYWORD_FIELDS) && info.indexes().containsAll(INTEGER_FIELDS)
                && expected != null && expected.equals(stored);
    }

    /** 逐项列出未就绪原因，避免只看到 ready=false 却不知道缺什么。 */
    private static String readinessError(Info info, boolean dimensionMatches, boolean distanceOk, boolean sparseOk,
            boolean indexesComplete, boolean fingerprintMatches) {
        List<String> reasons = new ArrayList<>();
        if (info.points() == null || info.points() <= 0) reasons.add("集合没有可检索的条款片段，请执行 sync --policy.rag.apply=true");
        if (!dimensionMatches) reasons.add("向量维度与当前 Embedding 模型不一致，请更换集合或重新发布");
        if (!distanceOk) reasons.add("距离类型应为 " + DISTANCE);
        if (!sparseOk) reasons.add("缺少 " + SPARSE + " 稀疏向量（" + SPARSE_MODIFIER + "）");
        if (!indexesComplete) reasons.add("payload 索引不完整");
        if (!fingerprintMatches) reasons.add("集合指纹与当前 Embedding 模型或分块前缀不一致，请重新发布");
        return String.join("；", reasons);
    }

    private static int chunkCount(PolicyRagSettings cfg, PolicyClauseCatalog catalog) {
        try {
            return PolicyPieces.pieces(catalog.entries(), cfg.fingerprint()).size();
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
