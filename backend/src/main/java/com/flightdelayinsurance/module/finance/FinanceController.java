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
    private final ReconciliationMetrics metrics;
    private final CheckpointService checkpoints;
    public FinanceController(JdbcTemplate db,ReconciliationMetrics metrics,CheckpointService checkpoints) {
        this.checkpoints=checkpoints;
        this.db=db;
        this.metrics=metrics;
    }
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
    record Anchor(LocalDateTime at,BigDecimal balance) {}
    private Anchor anchor(Account a,boolean before) {
        String order=before ? "<=? ORDER BY as_of DESC" : ">=? ORDER BY as_of ASC";
        var rows=db.query("SELECT as_of,balance_amount FROM account_checkpoint WHERE "+a.column()+
                        "=? AND as_of"+order+" LIMIT 1",
                (r,i)->new Anchor(r.getObject(1,LocalDateTime.class),r.getBigDecimal(2)),
                a.account(),before?a.start():a.end());
        return rows.isEmpty()?null:rows.getFirst();
    }

    // 两侧只读区间外的流水。不能从推算的期初重复累加区间内流水来充当实际期末。
    private BigDecimal boundary(Account a,Anchor snapshot,boolean before) {
        if (snapshot==null) return null;
        var from=before?snapshot.at():a.end();
        var to=before?a.start():snapshot.at();
        if (from.equals(to)) return snapshot.balance();
        var delta=db.queryForObject("SELECT COALESCE(SUM(IF(business_type=?,amount,-amount)),0) "+
                "FROM fund_transaction WHERE "+a.column()+"=? AND occurred_at>=? AND occurred_at<?",
                BigDecimal.class,a.credit(),a.account(),from,to);
        return before?snapshot.balance().add(delta):snapshot.balance().subtract(delta);
    }

    static String source(Anchor anchor,LocalDateTime boundary) {
        return anchor==null?"MISSING":anchor.at().equals(boundary)?"SNAPSHOT":"DERIVED";
    }
    private String money(BigDecimal amount) { return amount==null?null:amount.setScale(2).toPlainString(); }
    @PostMapping("/finance/checkpoints")
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public ApiResponse<?> capture(@RequestAttribute Actor actor,@RequestBody CheckpointService.Target target) {
        actor.allow(ADMIN);
        return success(Map.of("asOf",checkpoints.capture(target,false)));
    }

    @GetMapping("/finance/checkpoints")
    public ApiResponse<?> history(@RequestAttribute Actor actor,CheckpointService.Target target,Page page) {
        actor.allow(ADMIN);
        return success(page.query(db,"DATE_FORMAT(as_of,'%Y-%m-%dT%H:%i:%s.%fZ') asOf, "+
                "CAST(balance_amount AS CHAR) balanceAmount",
                "FROM account_checkpoint WHERE "+target.column()+"=?","as_of DESC",target.key()));
    }

    @GetMapping("/finance/reconciliation")
    public ApiResponse<?> reconcile(@RequestAttribute Actor actor,Account a) {
        actor.allow(ADMIN);
        a.validate(actor);
        var target=new CheckpointService.Target(a.walletId(),a.reserveId());
        // 先建立 ReadView 再取库时钟，避免 SQL 等待期间提交的流水落在读取时刻之后。
        var balances=db.queryForList("SELECT balance_amount FROM "+target.table()+" WHERE "+a.column()+"=?",
                BigDecimal.class,a.account());
        if (balances.isEmpty()) throw missing("账户");
        Anchor current=new Anchor(db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class),balances.getFirst());
        boolean live=a.end().isAfter(current.at());
        require(!a.start().isAfter(current.at()),"开始时间晚于当前时间");
        LocalDateTime until=live?current.at().plusNanos(1_000_000):a.end();
        var totals=db.queryForMap("""
            SELECT COALESCE(SUM(IF(business_type=?,amount,0)),0) income,
                   COALESCE(SUM(IF(business_type<>?,amount,0)),0) expense
            FROM fund_transaction WHERE
            """+a.column()+"=? AND occurred_at>=? AND occurred_at<?",a.credit(),a.credit(),a.account(),a.start(),until);
        BigDecimal in=(BigDecimal)totals.get("income"),out=(BigDecimal)totals.get("expense"),net=in.subtract(out);
        var result=new LinkedHashMap<String,Object>();
        Anchor left=anchor(a,true),right=live?current:anchor(a,false);
        var opening=boundary(a,left,true);
        var closing=live?current.balance():boundary(a,right,false);
        result.put("openingSource",source(left,a.start()));
        result.put("closingSource",live?"LIVE":source(right,a.end()));
        result.put("openingAnchor",left==null?null:left.at().toInstant(ZoneOffset.UTC));
        result.put("closingAnchor",right==null?null:right.at().toInstant(ZoneOffset.UTC));
        var expected=opening==null?null:opening.add(net);
        result.put("income",money(in));result.put("expense",money(out));result.put("net",money(net));
        result.put("currency","CNY");result.put("opening",money(opening));result.put("closing",money(closing));
        result.put("expected",money(expected));
        var difference=expected==null || closing==null?null:closing.subtract(expected);
        result.put("difference",money(difference));
        metrics.record(difference);
        return success(result);
    }
}
