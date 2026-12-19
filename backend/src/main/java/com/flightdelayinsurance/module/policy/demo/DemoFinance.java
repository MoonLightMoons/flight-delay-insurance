package com.flightdelayinsurance.module.policy.demo;

import com.flightdelayinsurance.module.policy.service.PremiumPort;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;
import java.math.BigDecimal;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.conflict;

@Component
@Profile("!business & policy-demo")
public class DemoFinance implements PremiumPort {
    private final JdbcTemplate db;
    public DemoFinance(JdbcTemplate db) { this.db=db; }

    @Transactional(propagation=Propagation.MANDATORY)
    public void collect(long pid,long uid,long reserve,BigDecimal amount,String currency) {
        if (db.update("""
            UPDATE insurance_reserve SET balance_amount=balance_amount+?
            WHERE reserve_id=? AND currency=?
            """,amount,reserve,currency)!=1) throw conflict("准备金账户或币种不匹配");
        if (db.update("""
            UPDATE passenger_wallet SET balance_amount=balance_amount-?
            WHERE passenger_id=? AND currency=? AND balance_amount>=?
            """,amount,uid,currency,amount)!=1) throw conflict("钱包余额不足或币种不匹配");
        if (db.update("""
            INSERT INTO fund_transaction(reserve_id,wallet_id,policy_id,claim_id,business_type,currency,amount,occurred_at)
            SELECT ?,wallet_id,?,NULL,'PREMIUM',?,?,UTC_TIMESTAMP(3)
            FROM passenger_wallet WHERE passenger_id=? AND currency=?
            """,reserve,pid,currency,amount,uid,currency)!=1) throw conflict("保费流水写入失败");
    }
}
