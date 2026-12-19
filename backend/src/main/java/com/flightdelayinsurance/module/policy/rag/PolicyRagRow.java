package com.flightdelayinsurance.module.policy.rag;

/** 检索命中的条款片段：条款本身及语义、词项与融合得分（未启用的一路为空）。 */
public record PolicyRagRow(PolicyClauseCatalog.ClauseEntry entry, Double score, Double similarity, Double lexical) {
    public String id() {
        return entry.id();
    }

    public String kind() {
        return entry.kind();
    }

    public String version() {
        return entry.version();
    }

    public String body() {
        return entry.body();
    }
}
