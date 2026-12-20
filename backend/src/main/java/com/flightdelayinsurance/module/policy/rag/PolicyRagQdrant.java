package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Qdrant REST 调用：统一拼接集合路径、注入密钥并取响应中的 result。 */
final class PolicyRagQdrant {
    private static final List<String> LOOPBACK = List.of("127.0.0.1", "localhost", "[::1]");

    private PolicyRagQdrant() {
    }

    /** 面向配置里的集合名（可能是别名）发起调用。 */
    static JsonNode call(PolicyRagSettings cfg, boolean write, String path, JsonNode body, String method) {
        return call(cfg, write, cfg.collection(), path, body, method);
    }

    /** 面向指定集合发起调用：全量重建需要在暂存集合上建库、写入与校验。 */
    static JsonNode call(PolicyRagSettings cfg, boolean write, String collection, String path, JsonNode body,
            String method) {
        return send(cfg, write, "/collections/" + collection + path, body, method);
    }

    /** 根路径调用（别名列表与别名切换都不挂在具体集合下）。 */
    static JsonNode root(PolicyRagSettings cfg, boolean write, String path, JsonNode body, String method) {
        return send(cfg, write, path, body, method);
    }

    private static JsonNode send(PolicyRagSettings cfg, boolean write, String path, JsonNode body, String method) {
        if (!PolicyRagUtil.has(cfg.q())) throw new PolicyRagException("未配置向量数据库");
        String key = write ? cfg.writeKey() : cfg.readKey();
        if (write && !PolicyRagUtil.has(key)) {
            String host = URI.create(cfg.q()).getHost();
            host = host == null ? "" : host.toLowerCase(Locale.ROOT);
            if (!LOOPBACK.contains(host))
                throw new PolicyRagException("创建集合或写入远程 Qdrant 需要单独配置 POLICY_QDRANT_WRITE_KEY，只读密钥不能代替");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (PolicyRagUtil.has(key)) headers.put("api-key", key);
        JsonNode response = PolicyRagHttp.request(cfg.q() + path, body, headers, method, 7000);
        return response == null || response.isNull() ? null : response.get("result");
    }
}
