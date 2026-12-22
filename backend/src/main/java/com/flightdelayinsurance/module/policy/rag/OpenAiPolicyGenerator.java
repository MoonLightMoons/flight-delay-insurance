package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.List;

/** 模型只接收消息和本次授权工具，业务凭据只用于 HTTP 头。 */
final class OpenAiPolicyGenerator {
    static JsonNode complete(PolicyRagSettings cfg, List<ObjectNode> messages, ArrayNode tools) {
        var chat=cfg.chat();
        ObjectNode payload=PolicyRagUtil.JSON.createObjectNode().put("model",chat.model())
                .put("temperature",0).put("max_tokens",1024);
        if ("api.deepseek.com".equalsIgnoreCase(URI.create(chat.base()).getHost()))
            payload.putObject("thinking").put("type","disabled");
        if (messages.stream().anyMatch(m -> m.path("tool_calls").valueStream()
                .anyMatch(call -> "search_knowledge".equals(call.at("/function/name").asText()))))
            payload.putObject("response_format").put("type","json_object");
        payload.set("messages",PolicyRagUtil.JSON.valueToTree(messages));
        payload.set("tools",tools);
        return call(chat,payload,cfg.chatTimeoutMs());
    }

    /** 限流或上游 5xx 时重试一次；其余错误直接上抛，由问答层回退到审核原文。 */
    private static JsonNode call(PolicyRagSettings.Provider chat, ObjectNode body,
            int timeoutMs) {
        PolicyRagException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return PolicyRagHttp.request(chat.base() + "/chat/completions", body,
                        PolicyRagHttp.auth(chat.key()), "POST", timeoutMs);
            } catch (PolicyRagException e) {
                last = e;
                boolean retry = e.status() == null || e.status() == 429 || e.status() >= 500;
                if (attempt==0 && Integer.valueOf(400).equals(e.status()) && body.remove("response_format")!=null)
                    continue;
                if (!retry) throw e;
                if (attempt == 0) {
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw last;
    }
}
