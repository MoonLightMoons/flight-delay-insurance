package com.flightdelayinsurance.module.policy.rag;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 知识库全量重建：条款更新或 Embedding 模型切换后，不再增量打补丁，而是
 * 新集合写入 → 完整性校验 → 别名原子切换。校验失败只清理未引用的自建集合，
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
     * 暂存集合名：稳定集合名 + 时间戳与随机后缀，并截断到 Qdrant 允许的 64 个字符，
     * 保证同一知识库的历代集合可以按前缀识别与清理。
     */
    static String stagingName(String collection, Instant at) {
        String suffix = SEPARATOR + STAMP.format(at) + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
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
        String name = cfg.collection();
        String previous = PolicyRagAlias.target(cfg, name);
        if (previous == null && PolicyRagCollection.inspect(cfg, name).exists())
            throw new PolicyRagException("同名物理集合已保留，请将发布端 POLICY_QDRANT_COLLECTION 改为未占用的新别名，验证后再切换应用配置");
        int dimension = PolicyRagCollection.probeDimension(cfg);
        PolicyRagCollection.create(cfg, staging, dimension);
        boolean activationStarted = false;
        try {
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
            if (!Objects.equals(previous, PolicyRagAlias.target(cfg, name)))
                throw new PolicyRagException("重建期间别名已变化，请核对当前发布版本");
            // 请求超时也可能已经生效。从这里开始绝不自动删除新集合。
            activationStarted = true;
            try {
                if (previous == null) PolicyRagAlias.create(cfg, name, staging);
                else PolicyRagAlias.swap(cfg, name, staging);
                if (!staging.equals(PolicyRagAlias.target(cfg, name)))
                    throw new PolicyRagException("别名未指向新集合");
            } catch (RuntimeException failure) {
                PolicyRagException error = new PolicyRagException("无法确认别名 " + name + " 的切换结果，已保留新集合 "
                        + staging + "，原指向 " + previous + "，请核对别名和版本后再操作");
                error.initCause(failure);
                throw error;
            }
            out.put("apply", true);
            out.put("switched", true);
            out.put("activeCollection", staging);
            out.put("previousCollection", previous);
            out.put("message", previous == null
                    ? "已切换到新集合，已建立别名，可执行 verify 复核检索"
                    : "已切换到新集合，旧集合保留以便回滚，确认无误后可手工删除");
            return out;
        } finally {
            if (!activationStarted) discard(cfg, staging);
        }
    }

    private static void discard(PolicyRagSettings cfg, String staging) {
        try {
            if (PolicyRagAlias.list(cfg).containsValue(staging)) {
                System.err.println("暂存集合 " + staging + " 已被别名引用，跳过清理");
                return;
            }
            PolicyRagCollection.delete(cfg, staging);
        } catch (RuntimeException e) {
            // 清理失败不能覆盖原始异常，只把需要人工处理的集合名打到 stderr 供排查。
            System.err.println("暂存集合 " + staging + " 未能删除，请手工清理：" + e.getMessage());
        }
    }
}
