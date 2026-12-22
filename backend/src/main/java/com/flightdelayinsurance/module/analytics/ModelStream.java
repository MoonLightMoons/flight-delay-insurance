package com.flightdelayinsurance.module.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** 合并兼容 Chat Completions 的增量消息。仅转发 answer 字段，不转发工具参数或推理片段。 */
final class ModelStream {
    private static final Pattern ANSWER = Pattern.compile("\"answer\"\\s*:\\s*\"");
    private final ObjectMapper json;
    private final Consumer<Object> send;
    private final StringBuilder text = new StringBuilder();
    private final Map<Integer,ObjectNode> calls = new TreeMap<>();
    private int cursor = -1;
    private boolean finished;

    ModelStream(ObjectMapper json, Consumer<Object> send) {
        this.json = json;
        this.send = send;
    }

    ObjectNode read(InputStream source) throws IOException {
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
                text.append(delta.path("content").asText());
                publish();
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

    private void publish() throws IOException {
        if (finished || !calls.isEmpty()) return;
        if (cursor < 0) {
            var match = ANSWER.matcher(text);
            if (!match.find()) return;
            cursor = match.end();
        }
        int start = cursor;
        while (cursor < text.length()) {
            char c = text.charAt(cursor);
            if (c == '"') { finished = true; break; }
            if (c == '\\') {
                if (cursor+1 >= text.length()) break;
                int size = text.charAt(cursor+1)=='u' ? 6 : 2;
                if (cursor+size > text.length()) break;
                cursor += size;
            } else cursor++;
        }
        if (cursor > start)
            send.accept(Map.of("delta",json.readTree("\""+text.substring(start,cursor)+"\"").asText()));
    }
}
