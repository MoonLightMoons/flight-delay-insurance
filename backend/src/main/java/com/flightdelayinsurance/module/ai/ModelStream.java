package com.flightdelayinsurance.module.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import com.flightdelayinsurance.common.exception.BusinessException;
import org.springframework.http.HttpStatus;

/** 合并兼容 Chat Completions 的增量消息。仅转发 content 字段，不转发工具参数或推理片段。 */
public final class ModelStream {
    private static final HttpClient CLIENT=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public static JsonNode request(String base,String key,int timeoutMs,ObjectMapper json,
                                   ObjectNode body,Consumer<Object> send) {
        var builder = HttpRequest.newBuilder(URI.create(base + "/chat/completions"))
                .timeout(Duration.ofMillis(timeoutMs)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.put("stream", true).toString()));
        if (key != null && !key.isBlank())
            builder.header("Authorization", "Bearer " + key);
        try {
            var response = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var input = response.body()) {
                if (response.statusCode() != 200)
                    throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "模型流式请求失败");
                var timeout = java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try { input.close(); } catch (IOException ignored) { }
                }, java.util.concurrent.CompletableFuture.delayedExecutor(timeoutMs,
                        java.util.concurrent.TimeUnit.MILLISECONDS));
                try {
                    return new ModelStream(json, send).read(input);
                } finally {
                    timeout.cancel(false);
                }
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "模型请求中断");
        } catch (IOException failure) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "模型响应未完成");
        }
    }

    private final ObjectMapper json;
    private final Consumer<Object> send;
    private final StringBuilder text = new StringBuilder();
    private final Map<Integer,ObjectNode> calls = new TreeMap<>();

    public ModelStream(ObjectMapper json, Consumer<Object> send) {
        this.json = json;
        this.send = send;
    }

    public ObjectNode read(InputStream source) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(source, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            if (!line.startsWith("data:")) continue;
            String packet = line.substring(5).strip();
            if ("[DONE]".equals(packet)) {
                var result = json.createObjectNode();
                var reply = result.putArray("choices").addObject().putObject("message")
                        .put("role","assistant").put("content",text.toString());
                if (!calls.isEmpty()) calls.values().forEach(reply.putArray("tool_calls")::add);
                return result;
            }
            var delta = json.readTree(packet).path("choices").path(0).path("delta");
            for (var part : delta.path("tool_calls")) appendCall(part);
            if (delta.hasNonNull("content")) {
                String chunk=delta.path("content").asText();
                text.append(chunk);
                if (!chunk.isEmpty() && calls.isEmpty()) send.accept(Map.of("delta",chunk));
            }
        }
        throw new EOFException();
    }

    private void appendCall(JsonNode part) {
        var call = calls.computeIfAbsent(part.path("index").asInt(), i -> json.createObjectNode().put("type","function"));
        if (part.hasNonNull("id")) call.put("id",part.path("id").asText());
        var function = call.withObject("/function");
        var next = part.path("function");
        for (String field : List.of("name","arguments"))
            if (next.hasNonNull(field)) function.put(field, function.path(field).asText("") + next.path(field).asText());
    }

}
