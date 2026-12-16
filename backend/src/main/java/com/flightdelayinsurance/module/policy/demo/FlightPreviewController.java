package com.flightdelayinsurance.module.policy.demo;

import com.flightdelayinsurance.common.api.ApiResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/** 团队库只提供公共航班。此配置不注册演示旅客、资金适配器和签发接口。 */
@Controller
@Profile("policy-preview")
public class FlightPreviewController {
    private final JdbcTemplate db;

    public FlightPreviewController(JdbcTemplate db) {
        this.db = db;
    }

    @GetMapping("/policies")
    public String view() { return "forward:/index.html"; }

    @GetMapping("/api/policy-demo") @ResponseBody
    public ApiResponse<?> preview() {
        return ApiResponse.success(Map.of("readOnly", true, "flights", PolicyFlights.available(db)));
    }
}
