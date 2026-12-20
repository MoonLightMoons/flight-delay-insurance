package com.flightdelayinsurance.module.analytics;

import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.rag.PolicyRagSettings;
import com.flightdelayinsurance.module.system.Actor;
import org.springframework.http.HttpStatus;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/** 精算分析 Agent 的模型与权限配置；地址校验与条款问答一致，只允许 HTTPS 或回环 HTTP。 */
record AgentSettings(String base, String key, String model, int timeoutMs, int maxToolCalls, double temperature,
        Set<String> roles) {
    static final int MAX_TOOL_CALLS = 5;

    static AgentSettings disabled() {
        return new AgentSettings("", null, "", 20000, 3, 0, Set.of(Actor.ADMIN));
    }

    boolean configured() {
        return base != null && !base.isEmpty() && model != null && !model.isBlank();
    }

    static AgentSettings from(Function<String, String> property) {
        return new AgentSettings(endpoint(property.apply("analytics-agent.base")),
                text(property.apply("analytics-agent.key")),
                trim(property.apply("analytics-agent.model")),
                number(property, "analytics-agent.timeout-ms", 20000, 3000, 60000),
                number(property, "analytics-agent.max-tool-calls", 3, 1, MAX_TOOL_CALLS),
                decimal(property, "analytics-agent.temperature", 0),
                roles(property.apply("analytics-agent.roles")));
    }

    /** 允许 ADMIN、OPS 及其组合；默认仅保险公司管理员，写错角色在启动时就报错。 */
    private static Set<String> roles(String value) {
        if (value == null || value.isBlank()) return Set.of(Actor.ADMIN);
        Set<String> roles = new LinkedHashSet<>();
        for (String item : value.split(",")) {
            String role = item.strip().toUpperCase(Locale.ROOT);
            if (role.isEmpty()) continue;
            switch (role) {
                case "ADMIN", "INSURER" -> roles.add(Actor.ADMIN);
                case "OPS", "OPERATIONS" -> roles.add(Actor.OPS);
                default -> throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                        "analytics-agent.roles 仅支持 ADMIN、OPS，当前为 " + item.strip());
            }
        }
        return roles.isEmpty() ? Set.of(Actor.ADMIN) : Set.copyOf(roles);
    }

    /** 控制器按配置放行，返回值可直接交给 Actor.allow。 */
    String[] allowed() {
        return roles.toArray(String[]::new);
    }

    private static String endpoint(String value) {
        if (value == null || value.isBlank()) return "";
        try {
            return PolicyRagSettings.endpoint(value.strip());
        } catch (RuntimeException e) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                    "分析模型地址必须使用 HTTPS，回环测试地址可以使用 HTTP");
        }
    }

    private static int number(Function<String, String> property, String name, int fallback, int min, int max) {
        String value = property.apply(name);
        if (value == null || value.isBlank()) return fallback;
        if (!value.matches("[0-9]{1,6}"))
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, name + " 应为整数");
        int parsed = Integer.parseInt(value);
        if (parsed < min || parsed > max)
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, name + " 应在 " + min + " 至 " + max + " 之间");
        return parsed;
    }

    private static double decimal(Function<String, String> property, String name, double fallback) {
        String value = property.apply(name);
        if (value == null || value.isBlank()) return fallback;
        try {
            double parsed = Double.parseDouble(value.strip());
            if (!Double.isFinite(parsed) || parsed < 0 || parsed > 2) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException e) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, name + " 应为 0 至 2 的小数");
        }
    }

    private static String trim(String value) {
        return value == null ? "" : value.strip();
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** 供测试与文档使用：展示当前允许的角色。 */
    List<String> roleList() {
        return List.copyOf(roles);
    }
}
