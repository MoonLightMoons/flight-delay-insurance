package com.flightdelayinsurance.module.finance;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import com.flightdelayinsurance.common.Page;
import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.module.system.Actor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.*;
import org.springframework.web.bind.annotation.*;
import static com.flightdelayinsurance.common.Inputs.*;
import static com.flightdelayinsurance.common.Sql.*;
import static com.flightdelayinsurance.common.api.ApiResponse.success;
import static com.flightdelayinsurance.module.system.Actor.*;

@RestController
@Profile("business")
@RequestMapping("/api")
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
public class FinanceController {
    private final JdbcTemplate db;
    public FinanceController(JdbcTemplate db) { this.db=db; }
    @GetMapping("/wallets/{walletId}")
    public ApiResponse<?> wallet(@RequestAttribute Actor actor,@PathVariable String walletId) {
        actor.allow(PASSENGER,ADMIN);
        if (!actor.admin() && !walletId.equals(actor.walletId())) throw forbidden();
        return success(one(db,"钱包","""
            SELECT CAST(wallet_id AS CHAR) walletId,currency,CAST(balance_amount AS CHAR) balanceAmount
            FROM passenger_wallet WHERE wallet_id=?
            """,id(walletId)));
    }
    @GetMapping("/reserves")
    public ApiResponse<?> reserves(@RequestAttribute Actor actor,Page page,@RequestParam(defaultValue="CNY") String currency) {
        actor.allow(ADMIN);
        require("CNY".equals(currency),"仅支持 CNY");
        return success(page.query(db,"CAST(reserve_id AS CHAR) reserveId,currency,CAST(balance_amount AS CHAR) balanceAmount",
            "FROM insurance_reserve WHERE currency=?","reserve_id",currency));
    }
    public record Account(String walletId,String reserveId,Instant from,Instant to) {
        void validate(Actor actor) {
            require((walletId==null)!=(reserveId==null),"钱包和准备金请选择一个");
            require(from!=null && to!=null && from.isBefore(to) &&
                    Duration.between(from,to).compareTo(Duration.ofDays(366))<=0,"请按 UTC 选择 366 天以内的区间");
            if (walletId==null || !actor.admin() && !walletId.equals(actor.walletId())) actor.allow(ADMIN);
            else actor.allow(ADMIN,PASSENGER);
        }
        String column() { return walletId==null?"reserve_id":"wallet_id"; }
        long account() { return id(walletId==null?reserveId:walletId); }
        String credit() { return walletId==null?"PREMIUM":"PAYOUT"; }
        LocalDateTime start() { return LocalDateTime.ofInstant(from,ZoneOffset.UTC); }
        LocalDateTime end() { return LocalDateTime.ofInstant(to,ZoneOffset.UTC); }
    }
    @GetMapping("/fund-transactions")
    public ApiResponse<?> entries(@RequestAttribute Actor actor,Page page,Account a,
            @RequestParam(required=false) String businessType,@RequestParam(required=false) String policyId) {
        a.validate(actor);
        var args=new ArrayList<Object>(List.of(a.account(),a.start(),a.end()));
        String sql="FROM fund_transaction WHERE "+a.column()+"=? AND occurred_at>=? AND occurred_at<?";
        if (businessType!=null) {
            require(Set.of("PREMIUM","PAYOUT").contains(businessType),"流水类型无效");
            sql+=" AND business_type=?"; args.add(businessType);
        }
        if (policyId!=null) { sql+=" AND policy_id=?"; args.add(id(policyId)); }
        return success(page.query(db,"""
            CAST(transaction_id AS CHAR) transactionId,CAST(policy_id AS CHAR) policyId,CAST(claim_id AS CHAR) claimId,
            business_type businessType,currency,CAST(amount AS CHAR) amount,
            DATE_FORMAT(occurred_at,'%Y-%m-%dT%H:%i:%s.%fZ') occurredAt,
            """+"IF(business_type='"+a.credit()+"','IN','OUT') direction",sql,"occurred_at DESC,transaction_id DESC",args.toArray()));
    }
    private BigDecimal checkpoint(Account account,LocalDateTime at) {
        return db.queryForObject("SELECT MAX(balance_amount) FROM account_checkpoint WHERE "+account.column()+"=? AND as_of=?",
                                  BigDecimal.class,account.account(),at);
    }
    private String money(BigDecimal amount) { return amount==null?null:amount.setScale(2).toPlainString(); }
    @GetMapping("/finance/reconciliation")
    public ApiResponse<?> reconcile(@RequestAttribute Actor actor,Account a) {
        actor.allow(ADMIN);
        a.validate(actor);
        var result=db.queryForMap("""
            SELECT COALESCE(SUM(IF(business_type=?,amount,0)),0) income,
                   COALESCE(SUM(IF(business_type<>?,amount,0)),0) expense
            FROM fund_transaction WHERE
            """+a.column()+"=? AND occurred_at>=? AND occurred_at<?",a.credit(),a.credit(),a.account(),a.start(),a.end());
        BigDecimal in=(BigDecimal)result.get("income"),out=(BigDecimal)result.get("expense"),net=in.subtract(out);
        var opening=checkpoint(a,a.start());var closing=checkpoint(a,a.end());
        var expected=opening==null?null:opening.add(net);
        result.put("income",money(in));result.put("expense",money(out));result.put("net",money(net));
        result.put("currency","CNY");result.put("opening",money(opening));result.put("closing",money(closing));
        result.put("expected",money(expected));
        result.put("difference",expected==null || closing==null?null:money(closing.subtract(expected)));
        return success(result);
    }
}
