package com.flightdelayinsurance.module.finance;

import com.flightdelayinsurance.module.policy.service.PremiumPort;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.conflict;

@Service
@Profile("business")
@Transactional(propagation=Propagation.MANDATORY)
public class SettlementService implements PremiumPort {
    private final JdbcTemplate db;
    public SettlementService(JdbcTemplate db) { this.db=db; }

    @Override public void collect(long policy,long passenger,long reserve,BigDecimal amount,String currency) {
        if (!"CNY".equals(currency)) throw conflict("保费币种不匹配");
        transfer(policy,passenger,reserve,null,amount);
    }
    /** 由已锁定航班、保单和案件的调用方传入当前核准金额。 */
    public void pay(long policy,long passenger,long reserve,long claim,BigDecimal amount) {
        LocalDateTime at=transfer(policy,passenger,reserve,claim,amount);
        if (db.update("""
            UPDATE insurance_claim SET status='PAID',paid_at=?
            WHERE claim_id=? AND policy_id=? AND status='APPROVED' AND payout_amount=?
            """,at,claim,policy,amount)!=1) throw conflict("案件状态已变化");
    }
    private LocalDateTime transfer(long policy,long passenger,long reserve,Long claim,BigDecimal amount) {
        if (amount.signum()<=0) throw conflict("结算金额必须为正");
        BigDecimal value=amount.setScale(2);
        // 一律先准备金再钱包，扣款的非负条件在行锁内判定。
        BigDecimal delta=claim==null?value:value.negate();
        if (db.update("""
            UPDATE insurance_reserve SET balance_amount=balance_amount+?
            WHERE reserve_id=? AND currency='CNY' AND balance_amount+?>=0
            """,delta,reserve,delta)!=1) throw conflict("准备金不足或账户异常");
        if (db.update("""
            UPDATE passenger_wallet SET balance_amount=balance_amount-?
            WHERE passenger_id=? AND currency='CNY' AND balance_amount-?>=0
            """,delta,passenger,delta)!=1) throw conflict("钱包余额不足或账户异常");
        var at=db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class);
        if (db.update("""
            INSERT INTO fund_transaction(reserve_id,wallet_id,policy_id,claim_id,business_type,currency,amount,occurred_at)
            SELECT p.reserve_id,w.wallet_id,p.policy_id,?,?,'CNY',?,?
            FROM insurance_policy p JOIN passenger_wallet w ON p.passenger_id=w.passenger_id
            WHERE p.policy_id=? AND p.reserve_id=? AND p.passenger_id=? AND p.currency='CNY'
            AND (p.status='PENDING' AND ? IS NULL AND p.premium_amount=? OR p.status IN ('ACTIVE','EXPIRED') AND ? IS NOT NULL)
            """,claim,claim==null?"PREMIUM":"PAYOUT",value,at,policy,reserve,passenger,claim,value,claim)!=1)
            throw conflict("流水与保单不匹配");
        return at;
    }
}
