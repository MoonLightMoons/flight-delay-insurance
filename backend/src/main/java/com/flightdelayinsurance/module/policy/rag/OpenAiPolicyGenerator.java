package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.List;

/** 模型只接收消息和本次授权工具，业务凭据只用于 HTTP 头。 */
final class OpenAiPolicyGenerator {
    static JsonNode complete(PolicyRagSettings cfg, List<ObjectNode> messages, ArrayNode tools, java.util.function.Consumer<Object> send) {
        var chat=cfg.chat();
        ObjectNode payload=PolicyRagUtil.JSON.createObjectNode().put("model",chat.model())
                .put("temperature",0).put("max_tokens",1024);
        if ("api.deepseek.com".equalsIgnoreCase(URI.create(chat.base()).getHost()))
            payload.putObject("thinking").put("type","disabled");
        payload.set("messages",PolicyRagUtil.JSON.valueToTree(messages));
        payload.set("tools",tools);
        if (send!=null)
            return com.flightdelayinsurance.module.ai.ModelStream.request(chat.base(),chat.key(),cfg.chatTimeoutMs(),
                    PolicyRagUtil.JSON,payload,send);
        return call(chat,payload,cfg.chatTimeoutMs());
    }

    /** 限流或上游 5xx 时重试一次；其余错误直接上抛。 */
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
