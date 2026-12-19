package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 访问 Embedding、Qdrant、Chat、Rerank 等 JSON 服务的 HTTP 封装。 */
final class PolicyRagHttp {
    @FunctionalInterface
    interface Sender {
        JsonNode send(String url, JsonNode body, Map<String, String> headers, String method, int timeoutMs);
    }

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private PolicyRagHttp() {
    }

    static Map<String, String> auth(String key) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (PolicyRagUtil.has(key)) headers.put("Authorization", "Bearer " + key);
        return headers;
    }

    static JsonNode request(String url, JsonNode body, Map<String, String> headers, String method, int timeoutMs) {
        try {
            Map<String, String> merged = new LinkedHashMap<>();
            merged.put("content-type", "application/json");
            if (headers != null) merged.putAll(headers);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(timeoutMs));
            merged.forEach(builder::header);
            if (body == null || "GET".equals(method)) {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                builder.method(method, HttpRequest.BodyPublishers.ofString(
                        PolicyRagUtil.JSON.writeValueAsString(body), StandardCharsets.UTF_8));
            }
            HttpResponse<String> response = CLIENT.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new PolicyRagException("服务返回 HTTP " + response.statusCode(), response.statusCode());
            String payload = response.body();
            return payload == null || payload.isEmpty() ? PolicyRagUtil.JSON.nullNode()
                    : PolicyRagUtil.JSON.readTree(payload);
        } catch (IOException e) {
            throw new PolicyRagException("服务请求失败");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PolicyRagException("服务请求中断");
        }
    }

    static List<List<Double>> embed(List<String> texts, PolicyRagSettings cfg, boolean query) {
        return embed(texts, cfg, query, PolicyRagHttp::request);
    }

    static List<List<Double>> embed(List<String> texts, PolicyRagSettings cfg, boolean query, Sender sender) {
        PolicyRagSettings.Provider embedding = cfg.embedding();
        if (embedding == null || !PolicyRagUtil.has(embedding.base()) || !PolicyRagUtil.has(embedding.model()))
            throw new PolicyRagException("缺少 Embedding 服务配置");
        String prefix = query ? cfg.queryPrefix() : cfg.documentPrefix();
        ObjectNode body = PolicyRagUtil.JSON.createObjectNode();
        body.put("model", embedding.model());
        var input = body.putArray("input");
        for (String text : texts) input.add((prefix == null ? "" : prefix) + text);
        body.put("encoding_format", "float");
        JsonNode response = sender.send(embedding.base() + "/embeddings", body, auth(embedding.key()), "POST",
                cfg.embedTimeoutMs());
        JsonNode data = response == null ? null : response.get("data");
        if (data == null || !data.isArray() || data.size() != texts.size())
            throw new PolicyRagException("向量数量不符");
        List<JsonNode> rows = new ArrayList<>();
        data.forEach(rows::add);
        rows.sort(java.util.Comparator.comparingDouble(row -> row.path("index").asDouble()));
        List<List<Double>> vectors = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            JsonNode row = rows.get(i);
            JsonNode index = row.get("index");
            JsonNode embeddingValues = row.get("embedding");
            if (index == null || !index.isNumber() || index.doubleValue() != i
                    || embeddingValues == null || !embeddingValues.isArray() || embeddingValues.isEmpty())
                throw new PolicyRagException("无效的语义向量");
            List<Double> vector = new ArrayList<>(embeddingValues.size());
            boolean anyNonZero = false;
            for (JsonNode value : embeddingValues) {
                if (!value.isNumber() || !Double.isFinite(value.doubleValue()))
                    throw new PolicyRagException("无效的语义向量");
                double number = value.doubleValue();
                if (number != 0) anyNonZero = true;
                vector.add(number);
            }
            if (!anyNonZero) throw new PolicyRagException("无效的语义向量");
            vectors.add(vector);
        }
        int dimension = vectors.get(0).size();
        if (vectors.stream().anyMatch(vector -> vector.size() != dimension))
            throw new PolicyRagException("向量维度不一致");
        return vectors;
    }
}
