package com.flightdelayinsurance.module.system.controller;

import com.flightdelayinsurance.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class HealthController {

    @GetMapping("/health")
    public ApiResponse<HealthStatus> health() {
        return ApiResponse.success(new HealthStatus("flight-delay-insurance", "UP"));
    }

    public record HealthStatus(String service, String status) {
    }
}
