package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 离线验收脚本使用的兼容问答接口（沿用原 Node 服务的 HTTP 契约）。
 * 仅在 --policy.rag.ask-api=true 时注册，默认由 Spring 应用进程内直接调用问答服务。
 */
@RestController
@ConditionalOnProperty(name = "policy.rag.ask-api", havingValue = "true")
public class PolicyRagAskController {
    private final PolicyQuestionService questions;

    public PolicyRagAskController(PolicyQuestionService questions) {
        this.questions = questions;
        if (!questions.configured())
            throw new IllegalStateException("请配置 Qdrant 和 Embedding 服务，详见 scripts/policy/README.md");
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("count", questions.clauseCount());
        body.put("chatConfigured", questions.chatConfigured());
        return body;
    }

    @PostMapping("/ask")
    public ResponseEntity<Object> ask(@RequestBody(required = false) String raw) {
        if (raw == null) return ResponseEntity.badRequest().body(Map.of());
        if (raw.length() > 4096) return ResponseEntity.status(413).body(Map.of());
        JsonNode input;
        try {
            input = PolicyRagUtil.JSON.readTree(raw);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of());
        }
        if (input == null || input.isMissingNode()) return ResponseEntity.badRequest().body(Map.of());
        try {
            ObjectNode result = questions.askRaw(input);
            if (result == null) return ResponseEntity.status(429).body(Map.of());
            return ResponseEntity.ok(result);
        } catch (RuntimeException e) {
            return ResponseEntity.status(503).body(Map.of("message", "检索服务暂不可用，请稍后查询。"));
        }
    }
}
