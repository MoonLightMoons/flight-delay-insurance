package com.flightdelayinsurance.module.policy.service;

import java.math.BigDecimal;

/** 实现须加入调用方的同一主库事务。 */
public interface PremiumPort {
    void collect(long policyId,long passengerId,long reserveId,BigDecimal amount,String currency);
}
