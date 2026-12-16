package com.flightdelayinsurance.module.policy.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.common.exception.BusinessException;
import org.springframework.http.HttpStatus;

import java.net.URI;
import java.net.http.*;
import java.time.Instant;
import java.time.Duration;
import java.util.Map;

final class PolicyQuestions {
    private static final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private PolicyQuestions() {}

    static boolean covered(Map<String,Object> policy, String occurredAt) {
        if (!("ACTIVE".equals(policy.get("status")) || "EXPIRED".equals(policy.get("status")))
                || occurredAt==null || policy.get("effectiveAt")==null || policy.get("expiresAt")==null) return false;
        var at=Instant.parse(occurredAt);
        return !at.isBefore(Instant.parse((String)policy.get("effectiveAt")))
                && at.isBefore(Instant.parse((String)policy.get("expiresAt")));
    }

    static ApiResponse<?> send(ObjectMapper json, ObjectNode data) {
        try {
            var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:18084/ask")).timeout(Duration.ofSeconds(45))
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(data.toString())).build();
            var res=client.send(req,HttpResponse.BodyHandlers.ofString());
            if (res.statusCode()==200) return ApiResponse.success(json.readTree(res.body()));
            if (res.statusCode()==429) throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS,"问答正在处理其他请求");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (java.io.IOException ignored) {}
        throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"条款服务暂不可用，仍可查看保单快照");
    }
}
