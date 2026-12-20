package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Qdrant 集合别名：对外只暴露一个稳定名字，全量重建在暂存集合完成校验后再原子切换，
 * 切换请求异常时保留两个集合，由发布端核对实际指向。
 */
final class PolicyRagAlias {
    private PolicyRagAlias() {
    }

    /** 列出全部别名，返回 alias -> collection。 */
    static Map<String, String> list(PolicyRagSettings cfg) {
        Map<String, String> out = new LinkedHashMap<>();
        JsonNode result = PolicyRagQdrant.root(cfg, false, "/aliases", null, "GET");
        if (result == null || !result.path("aliases").isArray())
            throw new PolicyRagException("无法确认 Qdrant 别名清单");
        for (JsonNode alias : result.path("aliases")) {
            String name = alias.path("alias_name").asText("");
            String target = alias.path("collection_name").asText("");
            if (name.isBlank() || target.isBlank()) throw new PolicyRagException("Qdrant 别名记录不完整");
            out.put(name, target);
        }
        return out;
    }

    /** 别名当前指向的集合；不是别名时返回 null。 */
    static String target(PolicyRagSettings cfg, String alias) {
        return list(cfg).get(alias);
    }

    /** 创建别名；已存在同名别名时先要显式删除，避免静默指向错误的集合。 */
    static void create(PolicyRagSettings cfg, String alias, String collection) {
        actions(cfg, actions().add(action("create_alias", alias, collection)));
    }

    /** 原子切换：一次请求里删掉旧别名再建立新指向，中间不会出现无别名的窗口。 */
    static void swap(PolicyRagSettings cfg, String alias, String collection) {
        ArrayNode actions = actions();
        actions.add(action("delete_alias", alias, null));
        actions.add(action("create_alias", alias, collection));
        actions(cfg, actions);
    }

    private static void actions(PolicyRagSettings cfg, ArrayNode actions) {
        ObjectNode body = PolicyRagUtil.JSON.createObjectNode();
        body.set("actions", actions);
        JsonNode result = PolicyRagQdrant.root(cfg, true, "/collections/aliases", body, "POST");
        if (result == null || !result.isBoolean() || !result.asBoolean())
            throw new PolicyRagException("Qdrant 未接受别名变更");
    }

    private static ObjectNode action(String type, String alias, String collection) {
        ObjectNode node = PolicyRagUtil.JSON.createObjectNode();
        ObjectNode detail = node.putObject(type);
        if ("create_alias".equals(type)) {
            detail.put("collection_name", collection);
            detail.put("alias_name", alias);
        } else {
            detail.put("alias_name", alias);
        }
        return node;
    }

    private static ArrayNode actions() {
        return PolicyRagUtil.JSON.createArrayNode();
    }
}
