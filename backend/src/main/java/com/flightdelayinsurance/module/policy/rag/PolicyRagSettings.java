package com.flightdelayinsurance.module.policy.rag;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 条款问答服务的环境配置：Qdrant、Embedding、Chat 与可选 Rerank 服务。 */
public record PolicyRagSettings(Provider chat, Provider embedding, Provider rerank, String fingerprint,
        String queryPrefix, String documentPrefix, String q, String collection, String readKey, String writeKey) {
    public record Provider(String base, String key, String model) {
    }

    private static final List<String> LOOPBACK = List.of("127.0.0.1", "localhost", "[::1]");
    private static final Pattern COLLECTION = Pattern.compile("^[a-z0-9_-]{1,64}$", Pattern.CASE_INSENSITIVE);

    public static PolicyRagSettings fromEnv() {
        return from(System::getenv);
    }

    public static PolicyRagSettings fromMap(Map<String, String> env) {
        return from(env::get);
    }

    /** 与原 Node 实现 settings(env) 一致：读取 POLICY_* 变量并校验地址与集合名称。 */
    public static PolicyRagSettings from(java.util.function.Function<String, String> env) {
        Provider embedding = provider(env, "EMBEDDING");
        String collection = env.apply("POLICY_QDRANT_COLLECTION");
        if (collection == null || collection.isEmpty()) collection = "s103_policy_v2";
        if (!COLLECTION.matcher(collection).matches()) throw new PolicyRagException("集合名称不合法");
        String q = endpoint(env.apply("POLICY_QDRANT_URL"));
        String queryPrefix = env.apply("POLICY_EMBEDDING_QUERY_PREFIX");
        if (queryPrefix == null) queryPrefix = "";
        String documentPrefix = env.apply("POLICY_EMBEDDING_DOCUMENT_PREFIX");
        if (documentPrefix == null) documentPrefix = "";
        String fingerprint = PolicyRagUtil.sha256Hex(PolicyRagUtil.jsonArray("policy-v2", embedding.model(),
                documentPrefix, queryPrefix));
        return new PolicyRagSettings(provider(env, "CHAT"), embedding, provider(env, "RERANK"), fingerprint,
                queryPrefix, documentPrefix, q, collection, emptyToNull(env.apply("POLICY_QDRANT_API_KEY")),
                emptyToNull(env.apply("POLICY_QDRANT_WRITE_KEY")));
    }

    /** 未配置 Qdrant 或 Embedding 时，问答接口返回 503。 */
    public boolean configured() {
        return PolicyRagUtil.has(q) && embedding != null && PolicyRagUtil.has(embedding.base())
                && PolicyRagUtil.has(embedding.model());
    }

    private static Provider provider(java.util.function.Function<String, String> env, String name) {
        return new Provider(endpoint(env.apply("POLICY_" + name + "_BASE_URL")),
                emptyToNull(env.apply("POLICY_" + name + "_API_KEY")), env.apply("POLICY_" + name + "_MODEL"));
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /**
     * 服务地址必须使用 HTTPS；回环测试地址允许 HTTP。拒绝内嵌账号、查询串与片段，
     * 并去掉末尾斜杠，返回值用于直接拼接 /embeddings、/chat/completions 或 /rerank。
     */
    public static String endpoint(String value) {
        if (value == null || value.isEmpty()) return "";
        URI uri;
        try {
            uri = new URI(value);
        } catch (Exception e) {
            throw new PolicyRagException("服务地址必须使用 HTTPS，回环测试地址可以使用 HTTP");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        String host = uri.getHost() == null ? null : uri.getHost().toLowerCase(java.util.Locale.ROOT);
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || host == null || !("https".equals(scheme) || ("http".equals(scheme) && LOOPBACK.contains(host))))
            throw new PolicyRagException("服务地址必须使用 HTTPS，回环测试地址可以使用 HTTP");
        StringBuilder out = new StringBuilder(scheme).append("://").append(host);
        int port = uri.getPort();
        if (port != -1 && !("https".equals(scheme) && port == 443) && !("http".equals(scheme) && port == 80))
            out.append(':').append(port);
        if (uri.getRawPath() != null) out.append(uri.getRawPath());
        while (out.length() > 0 && out.charAt(out.length() - 1) == '/') out.setLength(out.length() - 1);
        return out.toString();
    }

}
