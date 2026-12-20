package com.flightdelayinsurance.module.policy.rag;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库全量重建：条款更新或 Embedding 模型切换后，不再增量打补丁，而是
 * 新集合写入 → 完整性校验 → 别名原子切换。校验不通过就删掉暂存集合并抛出，
 * 线上集合与别名保持原样，避免重建失败影响已有知识库。
 */
final class PolicyRagRebuild {
    static final String SEPARATOR = "__";
    static final int MAX_NAME = 64;
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd't'HHmmss").withZone(ZoneOffset.UTC);

    private PolicyRagRebuild() {
    }

    /**
     * 暂存集合名：稳定集合名 + 时间戳后缀，并截断到 Qdrant 允许的 64 个字符，
     * 保证同一知识库的历代集合可以按前缀识别与清理。
     */
    static String stagingName(String collection, Instant at) {
        String suffix = SEPARATOR + STAMP.format(at);
        int keep = Math.min(collection.length(), MAX_NAME - suffix.length());
        return collection.substring(0, Math.max(1, keep)) + suffix;
    }

    static Map<String, Object> rebuild(PolicyRagSettings cfg, PolicyClauseCatalog catalog, boolean apply,
            String command) {
        List<PolicyPieces.Piece> pieces = PolicyPieces.pieces(catalog.entries(), cfg.fingerprint());
        String staging = stagingName(cfg.collection(), Instant.now());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("command", command);
        out.put("collection", cfg.collection());
        out.put("profile", cfg.fingerprint());
        out.put("embeddingModel", cfg.embedding() == null ? null : cfg.embedding().model());
        out.put("stagingCollection", staging);
        out.put("total", pieces.size());
        if (!apply) {
            out.put("apply", false);
            out.put("switched", false);
            out.put("message", "预演：加 --policy.rag.apply=true 才会写入新集合并切换别名");
            return out;
        }
        boolean switched = false;
        boolean created = false;
        try {
            int dimension = PolicyRagCollection.probeDimension(cfg);
            PolicyRagCollection.create(cfg, staging, dimension);
            created = true;
            int written = PolicyRagPublisher.write(cfg, staging, pieces);
            PolicyRagCollection.Info info = PolicyRagCollection.inspect(cfg, staging);
            PolicyRagCollection.Chunks chunks = PolicyRagCollection.chunks(cfg, catalog, staging);
            boolean structureOk = info.size() != null && info.size() == dimension
                    && PolicyRagCollection.DISTANCE.equals(info.distance())
                    && PolicyRagCollection.SPARSE_MODIFIER.equals(info.sparse())
                    && info.indexes().containsAll(PolicyRagCollection.KEYWORD_FIELDS)
                    && info.indexes().containsAll(PolicyRagCollection.INTEGER_FIELDS);
            out.put("vectorSize", info.size());
            out.put("written", written);
            out.put("expectedChunks", chunks.expected());
            out.put("writtenChunks", chunks.current());
            out.put("missingChunks", chunks.missing());
            out.put("digestMismatches", chunks.digestMismatch());
            out.put("chunksComplete", chunks.complete());
            if (!structureOk || !chunks.complete()) {
                throw new PolicyRagException("新集合校验未通过，已放弃切换（现有知识库不受影响）："
                        + (structureOk ? "片段不完整，缺少 " + chunks.missing() + " 个、摘要不一致 "
                        + chunks.digestMismatch() + " 个" : "集合结构或维度不符合约定"));
            }
            String previous = activate(cfg, staging, out);
            switched = true;
            out.put("apply", true);
            out.put("switched", true);
            out.put("activeCollection", staging);
            out.put("previousCollection", previous);
            out.put("message", previous == null
                    ? "已切换到新集合，旧集合已让出名称，可执行 verify 复核检索"
                    : "已切换到新集合，旧集合保留以便回滚，确认无误后可手工删除");
            return out;
        } finally {
            // 只清理本次创建的暂存集合：并发的另一次重建可能已占用同名暂存集合，不能替它删。
            if (!switched && created) discard(cfg, staging);
        }
    }

    /**
     * 让稳定名称指向新集合。已是别名时一次请求原子切换；
     * 历史部署里该名字还是物理集合，则先建临时别名兜底、删除旧集合后再原子改名，尽量缩短空窗。
     */
    private static String activate(PolicyRagSettings cfg, String staging, Map<String, Object> out) {
        String name = cfg.collection();
        Map<String, String> aliases = PolicyRagAlias.list(cfg);
        String previous = aliases.get(name);
        if (previous != null) {
            PolicyRagAlias.swap(cfg, name, staging);
            return previous;
        }
        PolicyRagCollection.Info legacy = PolicyRagCollection.inspect(cfg, name);
        if (!legacy.exists()) {
            PolicyRagAlias.create(cfg, name, staging);
            return null;
        }
        String pending = pendingName(name, staging);
        PolicyRagAlias.create(cfg, pending, staging);
        PolicyRagCollection.delete(cfg, name);
        PolicyRagAlias.swap(cfg, name, staging, pending);
        out.put("migratedFromCollection", name);
        return null;
    }

    private static String pendingName(String collection, String staging) {
        String suffix = SEPARATOR + staging.substring(staging.lastIndexOf(SEPARATOR) + SEPARATOR.length()) + "-p";
        int keep = Math.min(collection.length(), MAX_NAME - suffix.length());
        return collection.substring(0, Math.max(1, keep)) + suffix;
    }

    private static void discard(PolicyRagSettings cfg, String staging) {
        try {
            PolicyRagCollection.delete(cfg, staging);
        } catch (RuntimeException e) {
            // 清理失败不能覆盖原始异常，只把需要人工处理的集合名打到 stderr 供排查。
            System.err.println("暂存集合 " + staging + " 未能删除，请手工清理：" + e.getMessage());
        }
    }
}
