package com.flightdelayinsurance.module.policy.rag;

import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.module.system.Actor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 知识库运维状态接口，仅保险公司管理员可读，返回内容不含任何密钥。 */
@RestController
@Profile("business")
public class PolicyRagStatusController {
    private final PolicyRagStatus status;

    public PolicyRagStatusController(PolicyRagStatus status) {
        this.status = status;
    }

    @GetMapping("/api/policy-questions/status")
    public ApiResponse<?> report(@RequestAttribute Actor actor,
            @RequestParam(defaultValue = "false") boolean refresh) {
        actor.allow(Actor.ADMIN);
        return ApiResponse.success(status.report(refresh));
    }
}
