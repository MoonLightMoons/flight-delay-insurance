package com.flightdelayinsurance.module.policy.demo;

import java.time.Instant;
import java.util.Map;

final class PolicyQuestions {
    private PolicyQuestions() {}

    static boolean covered(Map<String,Object> policy, String occurredAt) {
        if (!("ACTIVE".equals(policy.get("status")) || "EXPIRED".equals(policy.get("status")))
                || occurredAt==null || policy.get("effectiveAt")==null || policy.get("expiresAt")==null) return false;
        var at=Instant.parse(occurredAt);
        return !at.isBefore(Instant.parse((String)policy.get("effectiveAt")))
                && at.isBefore(Instant.parse((String)policy.get("expiresAt")));
    }
}
