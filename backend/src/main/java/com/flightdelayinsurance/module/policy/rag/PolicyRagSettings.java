package com.flightdelayinsurance.module.policy.rag;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 条款问答服务的环境配置：Qdrant、Embedding、Chat 与可选 Rerank 服务。 */
public record PolicyRagSettings(Provider chat, Provider embedding, Provider rerank, String fingerprint,
        String queryPrefix, String documentPrefix, String q, String collection, String readKey, String writeKey,
        int embedTimeoutMs, int chatTimeoutMs, double minSimilarity, double strongSimilarity) {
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
        double minSimilarity = similarity(env, "POLICY_RAG_MIN_SIMILARITY", 0.78);
        double strongSimilarity = similarity(env, "POLICY_RAG_STRONG_SIMILARITY", 0.90);
        if (strongSimilarity <= minSimilarity)
            throw new PolicyRagException("POLICY_RAG_STRONG_SIMILARITY 必须大于 POLICY_RAG_MIN_SIMILARITY");
        return new PolicyRagSettings(provider(env, "CHAT"), embedding, provider(env, "RERANK"), fingerprint,
                queryPrefix, documentPrefix, q, collection, emptyToNull(env.apply("POLICY_QDRANT_API_KEY")),
                emptyToNull(env.apply("POLICY_QDRANT_WRITE_KEY")),
                millis(env, "POLICY_EMBEDDING_TIMEOUT_MS", 7000),
                millis(env, "POLICY_CHAT_TIMEOUT_MS", 12000),
                minSimilarity, strongSimilarity);
    }

    /** 未配置的必需项，用于把 503 的原因说清楚，而不是只报“未配置”。 */
    public List<String> missing() {
        List<String> out = new java.util.ArrayList<>();
        if (!PolicyRagUtil.has(q)) out.add("POLICY_QDRANT_URL");
        if (embedding == null || !PolicyRagUtil.has(embedding.base())) out.add("POLICY_EMBEDDING_BASE_URL");
        if (embedding == null || !PolicyRagUtil.has(embedding.model())) out.add("POLICY_EMBEDDING_MODEL");
        return List.copyOf(out);
    }

    /** 相似度阈值取 0 至 1；缺省沿用 0.78 / 0.90，换模型后可只调环境变量。 */
    private static double similarity(java.util.function.Function<String, String> env, String name, double fallback) {
        String value = env.apply(name);
        if (value == null || value.isBlank()) return fallback;
        try {
            double parsed = Double.parseDouble(value.strip());
            if (!Double.isFinite(parsed) || parsed < 0 || parsed > 1) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException e) {
            throw new PolicyRagException(name + " 应为 0 至 1 之间的小数");
        }
    }

    /** 未配置对话模型时条款解释回退到审核原文，问答本身仍可用。 */
    public boolean chatConfigured() {
        return chat != null && PolicyRagUtil.has(chat.base()) && PolicyRagUtil.has(chat.model());
    }

    /** 超时按毫秒解析，限制在 1 至 60 秒，避免生成调用占满请求线程。 */
    private static int millis(java.util.function.Function<String, String> env, String name, int fallback) {
        String value = env.apply(name);
        if (value == null || value.isBlank()) return fallback;
        if (!value.matches("[0-9]{1,6}")) throw new PolicyRagException(name + " 应为毫秒整数");
        int parsed = Integer.parseInt(value);
        if (parsed < 1000 || parsed > 60000) throw new PolicyRagException(name + " 应在 1000 至 60000 之间");
        return parsed;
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
