package com.flightdelayinsurance.module.policy;

import jakarta.validation.constraints.*;

public final class PolicyInput {
    private PolicyInput() {}
    public record Draft(@NotNull @Pattern(regexp="[A-Z0-9_]{1,20}") String productCode,
        @NotBlank @Size(max=40) String productName,@NotNull @Pattern(regexp="[0-9]{1,8}\\.[0-9]{1,8}") String termsVersion,
        String reserveId,@NotNull @Pattern(regexp="[0-9]{1,17}\\.[0-9]{2}") @DecimalMin("0.01") String premiumAmount,
        @NotNull @Pattern(regexp="[0-9]{1,17}\\.[0-9]{2}") @DecimalMin("0.01") String payoutAmount,
        @NotNull @Pattern(regexp="[0-9]{1,17}\\.[0-9]{2}") String cancellationAmount,
        @Min(1) @Max(10080) int cutoffMinutes,@Min(1) @Max(1440) int delayThresholdMinutes,
        @Min(1) @Max(336) int coverageHours,@NotBlank @Size(max=300) String exclusionText) {}


    public record State(String status) {}
    public record Buy(String flightId,String productId) {}
    public record Question(String question,String productId,String policyId,String flightId) {}
}
