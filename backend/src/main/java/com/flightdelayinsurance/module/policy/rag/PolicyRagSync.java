package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 条款知识库增量发布：按片段摘要比对差异，只为新增或有变动的片段生成并写入向量。 */
public final class PolicyRagSync {
    private PolicyRagSync() {
    }

    public static List<PolicyPieces.Piece> planSync(List<PolicyPieces.Piece> parts, Set<String> known) {
        return parts.stream().filter(piece -> !known.contains(piece.id())).toList();
    }

    public static Map<String, Object> sync(PolicyRagSettings cfg, boolean apply,
            List<PolicyClauseCatalog.ClauseEntry> entries) {
        List<PolicyPieces.Piece> parts = PolicyPieces.pieces(entries, cfg.fingerprint());
        JsonNode current = null;
        try {
            current = PolicyRagQdrant.call(cfg, apply, "", null, "GET");
        } catch (PolicyRagException e) {
            if (e.status() == null || e.status() != 404) throw e;
        }
        Set<String> known = new LinkedHashSet<>();
        if (current != null && !current.isNull()) {
            JsonNode params = current.path("config").path("params");
            if (!params.path("vectors").path("semantic").isObject()
                    || !params.path("sparse_vectors").path("bm25").isObject())
                throw new PolicyRagException("集合结构不匹配，请使用独立的投保知识库集合");
            for (int i = 0; i < parts.size(); i += 128) {
                List<String> ids = parts.subList(i, Math.min(parts.size(), i + 128)).stream()
                        .map(PolicyPieces.Piece::id).toList();
                ObjectNode query = PolicyRagUtil.JSON.createObjectNode();
                ArrayNode idNodes = query.putArray("ids");
                ids.forEach(idNodes::add);
                query.putArray("with_payload").add("digest");
                query.put("with_vector", false);
                JsonNode existing = PolicyRagQdrant.call(cfg, apply, "/points", query, "POST");
                if (existing == null || !existing.isArray())
                    throw new PolicyRagException("向量库点查询响应无效");
                for (JsonNode point : existing) {
                    JsonNode idNode = point.get("id");
                    JsonNode digestNode = point.path("payload").path("digest");
                    if (idNode == null || !idNode.isTextual() || !digestNode.isTextual()) continue;
                    String id = idNode.asText();
                    String digest = digestNode.asText();
                    if (parts.stream().anyMatch(piece -> piece.id().equals(id) && piece.digest().equals(digest)))
                        known.add(id);
                }
            }
        }
        List<PolicyPieces.Piece> changed = planSync(parts, known);
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total", parts.size());
        stats.put("unchanged", known.size());
        stats.put("pending", changed.size());
        stats.put("written", 0);
        if (!apply || changed.isEmpty()) return stats;

        JsonNode sizeNode = current == null ? null
                : current.path("config").path("params").path("vectors").path("semantic").path("size");
        Integer size = sizeNode != null && sizeNode.isIntegralNumber() ? sizeNode.asInt() : null;
        int written = 0;
        for (int i = 0; i < changed.size(); i += 16) {
            List<PolicyPieces.Piece> batch = changed.subList(i, Math.min(changed.size(), i + 16));
            List<String> texts = new ArrayList<>();
            for (PolicyPieces.Piece piece : batch)
                texts.add(piece.entry().title() + " " + piece.entry().article() + " " + piece.text());
            List<List<Double>> dense = PolicyRagHttp.embed(texts, cfg, false);
            if (size == null) {
                size = dense.get(0).size();
                ObjectNode create = PolicyRagUtil.JSON.createObjectNode();
                ObjectNode semantic = create.putObject("vectors").putObject("semantic");
                semantic.put("size", size);
                semantic.put("distance", "Cosine");
                create.putObject("sparse_vectors").putObject("bm25").put("modifier", "idf");
                PolicyRagQdrant.call(cfg, apply, "", create, "PUT");
                for (String field : List.of("kind", "productCode", "version", "profile")) {
                    ObjectNode index = PolicyRagUtil.JSON.createObjectNode();
                    index.put("field_name", field);
                    index.put("field_schema", "keyword");
                    PolicyRagQdrant.call(cfg, apply, "/index?wait=true", index, "PUT");
                }
            }
            if (size != dense.get(0).size())
                throw new PolicyRagException("模型维度与集合不符，请更换新集合");
            ArrayNode points = PolicyRagUtil.JSON.createArrayNode();
            for (int j = 0; j < batch.size(); j++) {
                PolicyPieces.Piece piece = batch.get(j);
                PolicyClauseCatalog.ClauseEntry entry = piece.entry();
                ObjectNode point = PolicyRagUtil.JSON.createObjectNode();
                point.put("id", piece.id());
                ObjectNode vector = point.putObject("vector");
                ArrayNode semantic = vector.putArray("semantic");
                dense.get(j).forEach(semantic::add);
                PolicySparse.SparseVector sparseVector = PolicySparse.sparse(
                        entry.title() + " " + entry.tags() + " " + piece.text(), true);
                ObjectNode bm25 = vector.putObject("bm25");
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
                points.add(point);
            }
            ObjectNode body = PolicyRagUtil.JSON.createObjectNode();
            body.set("points", points);
            JsonNode result = PolicyRagQdrant.call(cfg, apply, "/points?wait=true", body, "PUT");
            if (result == null || !"completed".equals(result.path("status").asText()))
                throw new PolicyRagException("向量写入未完成");
            written += points.size();
        }
        stats.put("pending", changed.size() - written);
        stats.put("written", written);
        return stats;
    }
}
