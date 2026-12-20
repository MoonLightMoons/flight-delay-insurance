package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 条款片段全量写入：知识库只有几十个片段，全量重建比增量比对更简单可靠，
 * 因此每次发布都向新集合写入完整片段集，再由调用方校验并切换。
 */
final class PolicyRagPublisher {
    private static final int EMBED_BATCH = 16;

    private PolicyRagPublisher() {
    }

    /** 把全部片段写入指定集合，返回实际写入的片段数。 */
    static int write(PolicyRagSettings cfg, String collection, List<PolicyPieces.Piece> pieces) {
        int written = 0;
        for (int i = 0; i < pieces.size(); i += EMBED_BATCH) {
            List<PolicyPieces.Piece> batch = pieces.subList(i, Math.min(pieces.size(), i + EMBED_BATCH));
            List<String> texts = new ArrayList<>();
            for (PolicyPieces.Piece piece : batch)
                texts.add(piece.entry().title() + " " + piece.entry().article() + " " + piece.text());
            List<List<Double>> dense = PolicyRagHttp.embed(texts, cfg, false);
            if (dense.size() != batch.size()) throw new PolicyRagException("Embedding 返回数量与片段数不一致");
            ArrayNode points = PolicyRagUtil.JSON.createArrayNode();
            for (int j = 0; j < batch.size(); j++) points.add(point(batch.get(j), dense.get(j), cfg));
            ObjectNode body = PolicyRagUtil.JSON.createObjectNode();
            body.set("points", points);
            JsonNode result = PolicyRagQdrant.call(cfg, true, collection, "/points?wait=true", body, "PUT");
            if (result == null || !"completed".equals(result.path("status").asText()))
                throw new PolicyRagException("向量写入未完成");
            written += points.size();
        }
        return written;
    }

    private static ObjectNode point(PolicyPieces.Piece piece, List<Double> dense, PolicyRagSettings cfg) {
        PolicyClauseCatalog.ClauseEntry entry = piece.entry();
        ObjectNode point = PolicyRagUtil.JSON.createObjectNode();
        point.put("id", piece.id());
        ObjectNode vector = point.putObject("vector");
        ArrayNode semantic = vector.putArray(PolicyRagCollection.DENSE);
        dense.forEach(semantic::add);
        PolicySparse.SparseVector sparseVector = PolicySparse.sparse(
                entry.title() + " " + entry.tags() + " " + piece.text(), true);
        ObjectNode bm25 = vector.putObject(PolicyRagCollection.SPARSE);
        ArrayNode indices = bm25.putArray("indices");
        sparseVector.indices().forEach(indices::add);
        ArrayNode values = bm25.putArray("values");
        sparseVector.values().forEach(values::add);
        ObjectNode payload = point.putObject("payload");
        payload.put("profile", cfg.fingerprint());
        payload.put("source", entry.id());
        payload.put("version", entry.version());
        payload.put("kind", entry.kind());
        payload.put("productCode", entry.productCode() == null ? "" : entry.productCode());
        payload.put("article", entry.article());
        payload.put("part", piece.part());
        payload.put("text", piece.text());
        payload.put("digest", piece.digest());
        payload.put("url", entry.url());
        return point;
    }
}
