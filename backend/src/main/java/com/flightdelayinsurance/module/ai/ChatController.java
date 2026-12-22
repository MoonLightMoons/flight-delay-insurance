package com.flightdelayinsurance.module.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.analytics.AnalyticsAgentService;
import com.flightdelayinsurance.module.policy.BusinessPolicies;
import com.flightdelayinsurance.module.policy.PolicyInput;
import com.flightdelayinsurance.module.system.Actor;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;

import static com.flightdelayinsurance.common.Inputs.require;

@RestController
@Profile("business")
public class ChatController {
    private final AnalyticsAgentService analytics;
    private final BusinessPolicies policies;
    private final ObjectMapper json;

    public ChatController(AnalyticsAgentService analytics, BusinessPolicies policies, ObjectMapper json) {
        this.analytics = analytics;
        this.policies = policies;
        this.json = json;
    }

    public record Query(@NotBlank @Size(max=500) String question, @Size(max=16) String topic, @Size(max=20) String productId,
                        @Size(max=20) String policyId, @Size(max=20) String flightId, @Size(max=36) String previous) {}
    record Scope(Actor actor, String topic, String product, String policy, String flight) {}
    static String memorySummary(JsonNode result) {
        // 账户事实可能变化。保留对话主题，不把历史金额、到账和理赔结论当作当前证据。
        if ("CLAIM".equals(result.path("source").asText()))
            return "上轮已查本人保单理赔记录。后续涉及案件或入账须重新调用 claim_record。";
        return result.path("answer").asText("");
    }

    record Memory(Scope scope, long expires, List<String> turns) {}
    private final Map<String, Memory> conversations = new LinkedHashMap<>();

    synchronized List<String> recall(String id, Scope scope) {
        conversations.values().removeIf(item -> item.expires() <= System.currentTimeMillis());
        if (id == null) return List.of();
        Memory memory = conversations.get(id);
        require(memory != null && memory.scope().equals(scope), "对话已失效或对象已变更，请新建对话");
        return memory.turns();
    }

    synchronized String remember(Scope scope, List<String> history, String turn) {
        if (conversations.size() >= 256) conversations.remove(conversations.keySet().iterator().next());
        var turns = new ArrayList<>(history);
        turns.add(turn);
        if (turns.size() > 6) turns.removeFirst();
        String id = UUID.randomUUID().toString();
        conversations.put(id, new Memory(scope, System.currentTimeMillis() + 15 * 60_000, List.copyOf(turns)));
        return id;
    }

    @PostMapping(value="/api/ai/chat", produces="text/event-stream")
    public void chat(@RequestAttribute Actor actor, @Valid @RequestBody Query q, HttpServletResponse response)
            throws IOException {
        boolean analysis = "analytics".equals(q.topic());
        if (analysis) actor.allow(analytics.allowed());
        else {
            actor.allow(Actor.PASSENGER);
            require("policy".equals(q.topic()) && q.question().length() <= 160, "请检查问题类型或长度");
        }
        var scope = new Scope(actor, q.topic(), q.productId(), q.policyId(), q.flightId());
        var history = recall(q.previous(), scope);
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("X-Accel-Buffering", "no");
        var writer = response.getWriter();
        Consumer<Object> send = data -> {
            writer.print("data: " + json.valueToTree(data).toString() + "\n\n");
            if (writer.checkError()) throw new IllegalStateException("对话连接已关闭");
        };
        long start = System.nanoTime();
        try {
            send.accept(Map.of("phase", analysis ? "正在分析问题" : "正在核验产品与保单"));
            String question = q.question().strip();
            JsonNode result = analysis ? analytics.converse(question, actor.admin(), history, send)
                    : policies.converse(actor,new PolicyInput.Question(question,q.productId(),q.policyId(),q.flightId()),history,send);
            String summary = memorySummary(result);
            String turn = json.createArrayNode().add(question).add(summary.substring(0, Math.min(600,summary.length()))).toString();
            send.accept(Map.of("result", result, "previous", remember(scope, history, turn)));
        } catch (BusinessException failure) {
            send.accept(Map.of("error", failure.getMessage(), "status", failure.getStatus().value()));
        } catch (RuntimeException failure) {
            if (!writer.checkError()) send.accept(Map.of("error", "本次问答未完成，请稍后重试", "status", 500));
        }
    }
}
