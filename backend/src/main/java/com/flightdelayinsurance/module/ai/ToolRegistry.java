package com.flightdelayinsurance.module.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.flightdelayinsurance.common.exception.BusinessException;
import java.util.*;
import java.util.function.*;

import static com.flightdelayinsurance.common.Inputs.bad;

/** 每次请求创建。模型只能选择本次绑定的闭包，不接受来自工具参数的身份。 */
public final class ToolRegistry {
    private record Entry(ObjectNode schema, Function<JsonNode,JsonNode> handler) {}
    private final Map<String,Entry> entries = new LinkedHashMap<>();
    private final Consumer<Object> events;
    public ToolRegistry(Consumer<Object> events) { this.events = events; }

    public void register(ObjectNode wire, Function<JsonNode,JsonNode> handler) {
        String name = wire.path("function").path("name").asText();
        if (name.isBlank() || entries.putIfAbsent(name,new Entry(wire,handler))!=null)
            throw new IllegalArgumentException("重复或缺少工具名");
    }
    public void add(String name,String description,Map<String,String> fields,List<String> required,
                    Function<JsonNode,JsonNode> handler) {
        var wire = JsonNodeFactory.instance.objectNode().put("type","function");
        var fn = wire.putObject("function").put("name",name).put("description",description);
        var schema = fn.putObject("parameters").put("type","object").put("additionalProperties",false);
        var props = schema.putObject("properties");
        fields.forEach((k,v)->props.putObject(k).put("type","string").put("description",v));
        required.forEach(schema.putArray("required")::add);
        register(wire, args -> {
            if (!args.isObject() || !fields.keySet().containsAll(args.properties().stream().map(Map.Entry::getKey).toList())
                    || required.stream().anyMatch(k -> args.path(k).asText("").isBlank()))
                throw bad("请按工具定义提供参数");
            for (var value:args) if (!value.isTextual() || value.asText().length()>300) throw bad("参数需要短文本");
            return handler.apply(args);
        });
    }
    public ArrayNode definitions() {
        var list=JsonNodeFactory.instance.arrayNode();
        entries.values().forEach(e->list.add(e.schema()));
        return list;
    }
    public boolean has(String name) { return entries.containsKey(name); }
    public JsonNode execute(String name, JsonNode args) {
        var entry=entries.get(name);
        if (entry==null) throw bad("工具未授权");
        long start=System.nanoTime();
        var event=new LinkedHashMap<String,Object>();
        event.put("tool",name);
        try {
            var data=entry.handler().apply(args);
            event.put("rowCount",data.isArray()?data.size():data.path("rowCount").asInt(1));
            if (data.has("parameters")) event.put("parameters",data.get("parameters"));
            if (data.has("truncated")) event.put("truncated",data.get("truncated"));
            return data;
        } catch (RuntimeException e) {
            event.put("errorType",e instanceof BusinessException?"REQUEST":"SERVICE");
            throw e;
        } finally {
            event.put("ms",(System.nanoTime()-start)/1_000_000);
            events.accept(event);
        }
    }
}
