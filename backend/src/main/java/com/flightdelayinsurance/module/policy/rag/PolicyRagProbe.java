package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 启动后异步核对条款知识库，未配置或未就绪时只告警，不影响航班、投保与理赔。 */
@Component
@Profile("business")
public class PolicyRagProbe implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(PolicyRagProbe.class);

    private final PolicyQuestionService questions;
    private final PolicyRagStatus status;

    public PolicyRagProbe(PolicyQuestionService questions, PolicyRagStatus status) {
        this.questions = questions;
        this.status = status;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!questions.configured()) {
            LOG.warn("条款检索未配置，条款问答将返回 503；请配置 POLICY_QDRANT_URL 与 POLICY_EMBEDDING_BASE_URL");
            return;
        }
        Thread.ofVirtual().name("policy-rag-probe").start(this::probe);
    }

    private void probe() {
        try {
            ObjectNode report = status.report(true);
            if (report.path("ready").asBoolean(false)) {
                LOG.info("条款检索就绪：collection={} vectorSize={} points={} embedding={} chat={} chunks={}",
                        report.path("collection").asText(), report.path("vectorSize").asInt(),
                        report.path("pointsCount").asLong(), report.path("embeddingModel").asText(),
                        report.path("chatConfigured").asBoolean(), report.path("chunkCount").asInt());
            } else {
                LOG.warn("条款检索未就绪：{}", report.path("error").asText("集合为空或状态异常"));
            }
        } catch (RuntimeException e) {
            LOG.warn("条款检索自检失败：{}", e.getMessage());
        }
    }
}
