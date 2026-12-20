package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

/** 条款知识库运行状态：集合结构、向量维度、发布片段数与模型配置，结果缓存 60 秒。 */
@Service
public class PolicyRagStatus {
    private static final long TTL_MS = 60_000;

    private final PolicyQuestionService questions;
    private volatile ObjectNode cached;
    private volatile long cachedAt;

    public PolicyRagStatus(PolicyQuestionService questions) {
        this.questions = questions;
    }

    /** refresh=true 时跳过缓存，用于部署后立即核对；外部失败写入 error 字段而不是抛出。 */
    public ObjectNode report(boolean refresh) {
        ObjectNode data = cached;
        if (!refresh && data != null && System.currentTimeMillis() - cachedAt < TTL_MS) return data;
        synchronized (this) {
            if (!refresh && cached != null && System.currentTimeMillis() - cachedAt < TTL_MS) return cached;
            PolicyRagSettings cfg = questions.settings();
            ObjectNode fresh;
            if (cfg == null) {
                fresh = PolicyRagUtil.JSON.createObjectNode();
                fresh.put("configured", false);
                fresh.put("reachable", false);
                fresh.put("error", "条款服务未初始化");
            } else {
                fresh = PolicyRagCollection.status(cfg, PolicyClauseCatalog.defaultCatalog());
            }
            cached = fresh;
            cachedAt = System.currentTimeMillis();
            return fresh;
        }
    }
}
