package com.flightdelayinsurance.module.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.flightdelayinsurance.common.exception.BusinessException;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.function.Function;

/** 每次问答独享消息与缓存。调用方只传入当前角色可用的工具分派器。 */
public final class AgentLoop {
    private AgentLoop() {}

    /** 保留真实的消息角色，历史只用于理解指代，不携带数据库标识和工具凭据。 */
    public static void appendTurns(List<ObjectNode> messages,List<String> turns) {
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        for (String turn:turns) {
            try {
                JsonNode pair=mapper.readTree(turn);
                if (!pair.isArray() || pair.size()!=2) continue;
                messages.add(messages.getFirst().objectNode().put("role","user").put("content",pair.get(0).asText()));
                messages.add(messages.getFirst().objectNode().put("role","assistant").put("content",pair.get(1).asText()));
            } catch (java.io.IOException ignored) {
                // 不能解析的历史轮次不进入模型。
            }
        }
    }

    public static String run(List<ObjectNode> history, int maxCalls,
            Function<List<ObjectNode>, JsonNode> model, Function<JsonNode, String> dispatch) {
        long start = System.nanoTime();
        var cache = new HashMap<List<String>, String>();
        boolean retried=false;
        int remaining = 96_000;
        while (System.nanoTime() - start < Duration.ofSeconds(45).toNanos()) {
            var reply = model.apply(history).path("choices").path(0).path("message");
            if (!(reply instanceof ObjectNode message))
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "模型返回格式无效");
            var batch = reply.path("tool_calls");
            if (!batch.isArray() || batch.isEmpty()) {
                String content=reply.path("content").asText("");
                if (cache.isEmpty() && !retried && !content.isBlank() && AgentReply.needsEvidence(content)) {
                    retried=true;
                    var reminder=message.objectNode().put("role","system").put("content",
                            "刚才回复含未核验内容。若需要事实请先调用工具，否则只用简短纯文字直接回答，不要数字、序号、日期或引用。");
                    remaining-=message.toString().length()+reminder.toString().length();
                    if (remaining<=0) return null;
                    history.add(message);
                    history.add(reminder);
                    continue;
                }
                return content;
            }
            history.add(message);
            int before = cache.size();
            remaining -= message.toString().length();
            for (var call : batch) {
                var fn = call.path("function");
                var key = List.of(fn.path("name").asText(), fn.path("arguments").asText());
                String result = cache.get(key);
                if (result == null) {
                    if (remaining <= 0 || (maxCalls > 0 && cache.size() >= maxCalls)
                            || System.nanoTime() - start >= Duration.ofSeconds(45).toNanos()) {
                        result = "预算已用完，本次工具未执行。";
                    } else {
                        result = dispatch.apply(call);
                        cache.put(key, result);
                    }
                }
                var feedback = message.objectNode().put("role", "tool")
                        .put("tool_call_id", call.path("id").asText()).put("content", result);
                history.add(feedback);
                remaining -= feedback.toString().length();
            }
            if (before == cache.size() || remaining <= 0 || (maxCalls > 0 && cache.size() >= maxCalls))
                break;
        }
        return null; // 由业务层用已核验结果收尾
    }
}
