package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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

    /**
     * 集合内的片段清单：expected 为按当前指纹重算的审核条款片段数，
     * current 为指纹匹配的片段数，stale 为旧指纹残留，missing/digestMismatch 为缺口与摘要漂移。
     */
    public record Chunks(int expected, int current, int stale, int unexpected, int missing, int digestMismatch,
            List<String> missingIds) {
        public boolean complete() {
            return expected > 0 && stale == 0 && unexpected == 0 && missing == 0 && digestMismatch == 0;
        }
    }

    /** 集合里一条片段的可核对信息。 */
    record Stored(String id, String digest, String profile) {
    }

    private PolicyRagCollection() {
    }

    /** 读取配置中集合（可能是别名）的元数据；集合不存在时返回 exists=false，不创建任何对象。 */
    public static Info inspect(PolicyRagSettings cfg) {
        return inspect(cfg, cfg.collection());
    }

    /** 读取指定集合的元数据；全量重建需要在暂存集合上做同样的结构核对。 */
    static Info inspect(PolicyRagSettings cfg, String collection) {
        JsonNode result;
        try {
            result = PolicyRagQdrant.call(cfg, false, collection, "", null, "GET");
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
            String physical = PolicyRagRebuild.stagingName(cfg.collection(), Instant.now());
            create(cfg, physical, size);
            PolicyRagAlias.create(cfg, cfg.collection(), physical);
            return inspect(cfg, physical);
        }
        if (current.size() == null)
            throw new PolicyRagException("集合缺少 " + DENSE + " 命名向量，请使用独立的投保知识库集合");
        requireCompatible(current);
        ensureIndexes(cfg, cfg.collection(), current.indexes());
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
    static void create(PolicyRagSettings cfg, String collection, int size) {
        JsonNode created = PolicyRagQdrant.call(cfg, true, collection, "", createBody(size), "PUT");
        if (created == null || !created.isBoolean() || !created.asBoolean())
            throw new PolicyRagException("无法确认集合创建成功：" + collection);
        for (String field : KEYWORD_FIELDS) createIndex(cfg, collection, field, false);
        for (String field : INTEGER_FIELDS) createIndex(cfg, collection, field, true);
    }

    /** 删除集合；不存在时视为已清理，保持命令可重复执行。 */
    static void delete(PolicyRagSettings cfg, String collection) {
        try {
            PolicyRagQdrant.call(cfg, true, collection, "", null, "DELETE");
        } catch (PolicyRagException e) {
            if (e.status() != null && e.status() == 404) return;
            throw e;
        }
    }

    static void ensureIndexes(PolicyRagSettings cfg, String collection, Set<String> existing) {
        for (String field : KEYWORD_FIELDS)
            if (!existing.contains(field)) createIndex(cfg, collection, field, false);
        for (String field : INTEGER_FIELDS)
            if (!existing.contains(field)) createIndex(cfg, collection, field, true);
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
        // 稳定名字通常是别名，重建后指向新的物理集合；把真实指向一并输出，便于确认切换结果。
        try {
            String target = PolicyRagAlias.target(cfg, cfg.collection());
            out.put("alias", target != null);
            out.put("activeCollection", target == null ? cfg.collection() : target);
        } catch (RuntimeException e) {
            out.put("alias", false);
        }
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
                Chunks chunks = chunks(cfg, catalog);
                out.put("embeddingDimension", dimension);
                out.put("dimensionMatches", dimensionMatches);
                out.put("distanceOk", distanceOk);
                out.put("sparseOk", sparseOk);
                out.put("indexesComplete", indexesComplete);
                out.put("expectedFingerprint", cfg.fingerprint());
                out.put("expectedChunks", chunks.expected());
                out.put("currentProfileChunks", chunks.current());
                out.put("staleChunks", chunks.stale());
                out.put("unexpectedChunks", chunks.unexpected());
                out.put("missingChunks", chunks.missing());
                out.put("digestMismatches", chunks.digestMismatch());
                ArrayNode missingIds = out.putArray("missingIds");
                chunks.missingIds().stream().limit(20).forEach(missingIds::add);
                out.put("chunksComplete", chunks.complete());
                boolean ready = ready(info, dimension, chunks);
                out.put("ready", ready);
                if (!ready) out.put("error", readinessError(dimensionMatches, distanceOk, sparseOk,
                        indexesComplete, chunks));
            } else {
                out.put("ready", false);
                out.put("error", "集合不存在，请先执行 --policy.rag.command=init 或全量重建 rebuild");
            }
        } catch (RuntimeException e) {
            out.put("reachable", false);
            out.put("ready", false);
            out.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        return out;
    }

    private static void createIndex(PolicyRagSettings cfg, String collection, String field, boolean integer) {
        PolicyRagQdrant.call(cfg, true, collection, "/index?wait=true", indexBody(field, integer), "PUT");
    }

    /**
     * 全量核对当前指纹下的片段清单：不再抽样单点，而是按审核条款清单重算预期片段，
     * 逐条比对 ID 与摘要，并统计旧指纹残留与多余片段，避免新旧数据共存或只发布一部分时误判就绪。
     */
    static Chunks chunks(PolicyRagSettings cfg, PolicyClauseCatalog catalog) {
        return chunks(cfg, catalog, cfg.collection());
    }

    static Chunks chunks(PolicyRagSettings cfg, PolicyClauseCatalog catalog, String collection) {
        Map<String, String> expected = new LinkedHashMap<>();
        for (PolicyPieces.Piece piece : PolicyPieces.pieces(catalog.entries(), cfg.fingerprint()))
            expected.put(piece.id(), piece.digest());
        return compare(expected, scroll(cfg, collection), cfg.fingerprint());
    }

    static Chunks compare(Map<String, String> expected, List<Stored> stored, String fingerprint) {
        Map<String, String> current = new LinkedHashMap<>();
        int stale = 0;
        for (Stored point : stored) {
            if (fingerprint != null && fingerprint.equals(point.profile())) current.put(point.id(), point.digest());
            else stale++;
        }
        int missing = 0;
        int mismatch = 0;
        int unexpected = 0;
        List<String> missingIds = new ArrayList<>();
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            String digest = current.get(entry.getKey());
            if (digest == null) {
                missing++;
                missingIds.add(entry.getKey());
            } else if (!digest.equals(entry.getValue())) {
                mismatch++;
            }
        }
        for (String id : current.keySet()) if (!expected.containsKey(id)) unexpected++;
        return new Chunks(expected.size(), current.size(), stale, unexpected, missing, mismatch, List.copyOf(missingIds));
    }

    /** 分页读取全部片段的 id、摘要与指纹，单页上限 256 条。 */
    static List<Stored> scroll(PolicyRagSettings cfg) {
        return scroll(cfg, cfg.collection());
    }

    static List<Stored> scroll(PolicyRagSettings cfg, String collection) {
        List<Stored> out = new ArrayList<>();
        JsonNode offset = null;
        for (int page = 0; page < 100; page++) {
            ObjectNode body = PolicyRagUtil.JSON.createObjectNode();
            body.put("limit", 256);
            body.putArray("with_payload").add("profile").add("digest");
            body.put("with_vector", false);
            if (offset != null && !offset.isNull()) body.set("offset", offset);
            JsonNode result = PolicyRagQdrant.call(cfg, false, collection, "/points/scroll", body, "POST");
            JsonNode points = result == null ? null : result.path("points");
            if (points == null || !points.isArray() || points.isEmpty()) break;
            for (JsonNode point : points) {
                JsonNode payload = point.path("payload");
                out.add(new Stored(point.path("id").asText(""), payload.path("digest").asText(""),
                        payload.path("profile").asText("")));
            }
            offset = result.get("next_page_offset");
            if (offset == null || offset.isNull()) break;
        }
        return out;
    }

    /** 就绪判定：结构、维度与片段完整性全部满足；status、verify 与回归测试共用同一套口径。 */
    static boolean ready(Info info, int dimension, Chunks chunks) {
        return info.exists() && info.size() != null && info.size() == dimension
                && DISTANCE.equals(info.distance()) && SPARSE_MODIFIER.equals(info.sparse())
                && info.indexes().containsAll(KEYWORD_FIELDS) && info.indexes().containsAll(INTEGER_FIELDS)
                && chunks.complete();
    }

    /** 逐项列出未就绪原因，避免只看到 ready=false 却不知道缺什么。 */
    private static String readinessError(boolean dimensionMatches, boolean distanceOk, boolean sparseOk,
            boolean indexesComplete, Chunks chunks) {
        List<String> reasons = new ArrayList<>();
        if (chunks.expected() <= 0) reasons.add("条款清单没有可发布的片段，请检查 docs/ai/clauses.json");
        if (chunks.missing() > 0)
            reasons.add("缺少 " + chunks.missing() + " 个当前条款片段（" + sample(chunks.missingIds())
                    + "），请执行 rebuild --policy.rag.apply=true 全量重建");
        if (chunks.digestMismatch() > 0)
            reasons.add("有 " + chunks.digestMismatch() + " 个片段摘要与审核条款不一致，请全量重建");
        if (chunks.stale() > 0)
            reasons.add("集合中有 " + chunks.stale() + " 个旧指纹片段（旧 Embedding 模型或旧条款残留），请全量重建");
        if (chunks.unexpected() > 0)
            reasons.add("集合中有 " + chunks.unexpected() + " 个条款清单之外的片段，请全量重建");
        if (!dimensionMatches) reasons.add("向量维度与当前 Embedding 模型不一致，请更换集合或重新发布");
        if (!distanceOk) reasons.add("距离类型应为 " + DISTANCE);
        if (!sparseOk) reasons.add("缺少 " + SPARSE + " 稀疏向量（" + SPARSE_MODIFIER + "）");
        if (!indexesComplete) reasons.add("payload 索引不完整");
        return String.join("；", reasons);
    }

    private static String sample(List<String> ids) {
        if (ids.isEmpty()) return "无需补齐";
        return String.join("、", ids.subList(0, Math.min(3, ids.size()))) + (ids.size() > 3 ? " 等" : "");
    }

    private static int chunkCount(PolicyRagSettings cfg, PolicyClauseCatalog catalog) {
        try {
            return PolicyPieces.pieces(catalog.entries(), cfg.fingerprint()).size();
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
