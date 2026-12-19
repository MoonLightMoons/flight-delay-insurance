package com.flightdelayinsurance.module.policy.rag;

/** 问答时随问题传入的业务事实，只包含审核所需字段，不含旅客、保单或资金标识。 */
public record PolicyQaContext(String source, String flightStatus, String departureUtc, String policyStatus,
        Boolean coveredEvent, Integer arrivalDelayMinutes) {
}
