package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** Qdrant 混合检索：semantic 与 bm25 两路召回、摘要复核、按条款去重与可选重排。 */
public final class PolicyRagQdrantSearch implements PolicySearch {
    private static final int QUERY_TIMEOUT_MS = 7000;
    private static final int RERANK_TIMEOUT_MS = 3500;

    private final PolicyClauseCatalog catalog;

    public PolicyRagQdrantSearch(PolicyClauseCatalog catalog) {
        this.catalog = catalog;
    }

    @Override
    public List<PolicyRagRow> search(String text, PolicyClauseCatalog.ReviewProduct product, String scope,
            PolicyRagSettings cfg, String strategy, int limit) {
        List<PolicyPieces.Piece> allowed = PolicyPieces.pieces(catalog.eligible(product, scope), cfg.fingerprint());
        if (allowed.isEmpty()) return List.of();
        LinkedHashMap<String, PolicyPieces.Piece> byId = new LinkedHashMap<>();
        for (PolicyPieces.Piece piece : allowed) byId.put(piece.id(), piece);

        ObjectNode sim = condition();
        ArrayNode simMust = sim.putArray("must");
        simMust.add(match("kind", "SIM"));
        simMust.add(match("productCode", product.productCode()));
        simMust.add(match("version", product.termsVersion()));
        ObjectNode pub = match("kind", "PUBLIC");

        ObjectNode boundary;
        if ("public".equals(scope)) {
            boundary = pub;
        } else if ("sim".equals(scope)) {
            boundary = sim;
        } else {
            boundary = PolicyRagUtil.JSON.createObjectNode();
            boundary.putArray("should").add(sim).add(pub);
        }
        ObjectNode filter = PolicyRagUtil.JSON.createObjectNode();
        ArrayNode filterMust = filter.putArray("must");
        filterMust.add(boundary);
        filterMust.add(match("profile", cfg.fingerprint()));
        ObjectNode hasId = PolicyRagUtil.JSON.createObjectNode();
        ArrayNode ids = hasId.putArray("has_id");
        for (String id : byId.keySet()) ids.add(id);
        filterMust.add(hasId);

        ArrayNode searches = PolicyRagUtil.JSON.createArrayNode();
        List<String> usings = new ArrayList<>();
        if (!"bm25".equals(strategy)) {
            List<Double> dense = PolicyRagHttp.embed(List.of(text), cfg, true).get(0);
            ArrayNode vector = PolicyRagUtil.JSON.createArrayNode();
            dense.forEach(vector::add);
            searches.add(searchRequest("semantic", vector, filter, limit));
            usings.add("semantic");
        }
        if (!"dense".equals(strategy)) {
            PolicySparse.SparseVector words = PolicySparse.sparse(text, false);
            if (!words.indices().isEmpty()) {
                ObjectNode sparse = PolicyRagUtil.JSON.createObjectNode();
                ArrayNode indices = sparse.putArray("indices");
                for (long index : words.indices()) indices.add(index);
                ArrayNode values = sparse.putArray("values");
                for (double value : words.values()) values.add(value);
                searches.add(searchRequest("bm25", sparse, filter, limit));
                usings.add("bm25");
            }
        }
        if (searches.isEmpty()) return List.of();

        ObjectNode body = PolicyRagUtil.JSON.createObjectNode();
        body.set("searches", searches);
        JsonNode batch = PolicyRagQdrant.call(cfg, false, "/points/query/batch", body, "POST");
        if (batch == null || !batch.isArray()) throw new PolicyRagException("向量检索响应无效");

        List<List<PolicyRagRrf.Ranked>> lists = new ArrayList<>();
        for (JsonNode entry : batch) {
            List<PolicyRagRrf.Ranked> list = new ArrayList<>();
            for (JsonNode point : entry.path("points")) {
                JsonNode idNode = point.get("id");
                String id = idNode != null && idNode.isTextual() ? idNode.asText() : null;
                JsonNode digestNode = point.path("payload").path("digest");
                String digest = digestNode.isTextual() ? digestNode.asText() : null;
                PolicyPieces.Piece piece = id == null ? null : byId.get(id);
                if (piece != null && piece.digest().equals(digest))
                    list.add(new PolicyRagRrf.Ranked(id, point.path("score").asDouble()));
            }
            lists.add(list);
        }
        List<PolicyRagRrf.Ranked> order = lists.size() == 1 ? lists.get(0) : PolicyRagRrf.rrf(lists);

        // 多段命中同一条款时仅引用一次；只保留审核清单内的正文和链接。
        LinkedHashMap<String, PolicyRagRow> found = new LinkedHashMap<>();
        for (PolicyRagRrf.Ranked hit : order) {
            PolicyPieces.Piece piece = byId.get(hit.id());
            PolicyClauseCatalog.ClauseEntry entry = piece.entry();
            if (!found.containsKey(entry.id())) {
                Double similarity = scoreFor(lists, usings, "semantic", hit.id());
                Double lexical = scoreFor(lists, usings, "bm25", hit.id());
                found.put(entry.id(), new PolicyRagRow(entry, hit.score(), similarity, lexical));
            }
        }
        List<PolicyRagRow> rows = new ArrayList<>(found.values());

        PolicyRagSettings.Provider rerank = cfg.rerank();
        if ("hybrid".equals(strategy) && rerank != null && PolicyRagUtil.has(rerank.base())
                && PolicyRagUtil.has(rerank.model()) && rows.size() > 1) {
            try {
                ObjectNode request = PolicyRagUtil.JSON.createObjectNode();
                request.put("model", rerank.model());
                request.put("query", text);
                ArrayNode documents = request.putArray("documents");
                for (PolicyRagRow row : rows) documents.add(row.entry().title() + " " + row.entry().body());
                request.put("top_n", rows.size());
                JsonNode response = PolicyRagHttp.request(rerank.base() + "/rerank", request,
                        PolicyRagHttp.auth(rerank.key()), "POST", RERANK_TIMEOUT_MS);
                JsonNode results = response == null ? null : response.get("results");
                List<Integer> ranked = new ArrayList<>();
                if (results != null && results.isArray()) {
                    for (JsonNode item : results) {
                        JsonNode index = item.get("index");
                        if (index == null || !index.isNumber()
                                || index.doubleValue() != Math.rint(index.doubleValue())) {
                            ranked.clear();
                            break;
                        }
                        ranked.add(index.asInt());
                    }
                }
                boolean valid = ranked.size() == rows.size() && new HashSet<>(ranked).size() == rows.size();
                if (valid) {
                    for (int index : ranked)
                        if (index < 0 || index >= rows.size()) {
                            valid = false;
                            break;
                        }
                }
                if (valid) {
                    List<PolicyRagRow> reordered = new ArrayList<>();
                    for (int index : ranked) reordered.add(rows.get(index));
                    rows = reordered;
                }
            } catch (RuntimeException ignored) {
                // 重排不可用或返回越界编号时沿用 RRF 排名。
            }
        }
        return new ArrayList<>(rows.subList(0, Math.min(limit, rows.size())));
    }

    private static Double scoreFor(List<List<PolicyRagRrf.Ranked>> lists, List<String> usings, String name,
            String id) {
        int position = usings.indexOf(name);
        if (position < 0) return null;
        for (PolicyRagRrf.Ranked hit : lists.get(position))
            if (hit.id().equals(id)) return hit.score();
        return null;
    }

    private static ObjectNode condition() {
        return PolicyRagUtil.JSON.createObjectNode();
    }

    private static ObjectNode match(String key, String value) {
        ObjectNode node = condition();
        node.put("key", key);
        node.putObject("match").put("value", value);
        return node;
    }

    private static ObjectNode searchRequest(String using, JsonNode query, ObjectNode filter, int limit) {
        ObjectNode search = condition();
        search.put("using", using);
        search.set("query", query);
        search.set("filter", filter);
        search.put("limit", Math.max(limit, 8));
        search.putArray("with_payload").add("digest");
        search.put("with_vector", false);
        return search;
    }
}
