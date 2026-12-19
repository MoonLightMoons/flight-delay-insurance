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
    static final List<String> KEYWORD_FIELDS = List.of("kind", "productCode", "version", "profile", "source");
    static final List<String> INTEGER_FIELDS = List.of("part");
    static final String PROBE_TEXT = "航延险条款向量维度探测";

    public record Info(boolean exists, Integer size, String distance, Long points, String status,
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
            if (e.status() != null && e.status() == 404) return new Info(false, null, null, null, null, Set.of());
            throw e;
        }
        return parse(result);
    }

    static Info parse(JsonNode result) {
        if (result == null || result.isNull()) return new Info(false, null, null, null, null, Set.of());
        JsonNode dense = result.path("config").path("params").path("vectors").path(DENSE);
        Integer size = dense.path("size").isIntegralNumber() ? dense.path("size").asInt() : null;
        String distance = dense.path("distance").isTextual() ? dense.path("distance").asText() : null;
        Long points = result.path("points_count").isIntegralNumber() ? result.path("points_count").asLong() : null;
        String status = result.path("status").isTextual() ? result.path("status").asText() : null;
        Set<String> indexes = new LinkedHashSet<>();
        result.path("payload_schema").fieldNames().forEachRemaining(indexes::add);
        return new Info(true, size, distance, points, status, indexes);
    }

    /** 集合缺失时按当前 Embedding 维度创建，已存在时只补齐缺失的索引。 */
    public static Info ensure(PolicyRagSettings cfg) {
        Info current = inspect(cfg);
        if (!current.exists()) {
            int size = probeDimension(cfg);
            create(cfg, size);
            return inspect(cfg);
        }
        if (current.size() == null)
            throw new PolicyRagException("集合缺少 " + DENSE + " 命名向量，请使用独立的投保知识库集合");
        ensureIndexes(cfg, current.indexes());
        return current;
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
                out.put("pointsCount", info.points());
                out.put("collectionStatus", info.status());
                ArrayNode indexes = out.putArray("payloadIndexes");
                new ArrayList<>(info.indexes()).stream().sorted().forEach(indexes::add);
                out.put("embeddingDimension", dimension);
                out.put("dimensionMatches", info.size() != null && info.size() == dimension);
                out.put("indexesComplete", info.indexes().containsAll(KEYWORD_FIELDS)
                        && info.indexes().containsAll(INTEGER_FIELDS));
                out.put("ready", info.points() != null && info.points() > 0
                        && info.size() != null && info.size() == dimension);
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

    private static int chunkCount(PolicyRagSettings cfg, PolicyClauseCatalog catalog) {
        try {
            return PolicyPieces.pieces(catalog.entries(), cfg.fingerprint()).size();
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
