package com.flightdelayinsurance.module.analytics;

import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.module.system.Actor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;

import static com.flightdelayinsurance.common.Inputs.require;

/** 精算分析的唯一自然语言入口；权限、并发与工具白名单都在服务端约束。 */
@RestController
@Profile("business")
@RequestMapping("/api/analytics")
public class AnalyticsAgentController {
    private final AnalyticsAgentService agent;

    public AnalyticsAgentController(AnalyticsAgentService agent) {
        this.agent = agent;
    }

    public record Query(@NotBlank @Size(max = 500) String question, @Size(max = 16) String chartPreference) {
    }

    @PostMapping("/agent/queries")
    public ApiResponse<?> ask(@RequestAttribute Actor actor, @Valid @RequestBody Query body) {
        actor.allow(agent.allowed());
        String preference = body.chartPreference() == null || body.chartPreference().isBlank()
                ? "AUTO" : body.chartPreference().strip().toUpperCase(Locale.ROOT);
        require(AgentChart.TYPES.contains(preference), "图表类型无效");
        return ApiResponse.success(agent.ask(body.question().strip(), preference, actor.admin()));
    }
}
