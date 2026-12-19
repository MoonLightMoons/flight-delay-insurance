package com.flightdelayinsurance.module.claim;

import java.time.*;
import java.util.*;
import java.math.BigDecimal;
import com.fasterxml.jackson.databind.*;
import com.flightdelayinsurance.common.Transactions;
import com.flightdelayinsurance.module.finance.SettlementService;
import com.flightdelayinsurance.module.system.Actor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static com.flightdelayinsurance.common.Sql.*;
import static com.flightdelayinsurance.common.Inputs.*;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.conflict;

@Service
@Profile("business")
public class ClaimService {
    private final JdbcTemplate db;
    private final Transactions tx;
    private final ObjectMapper json;
    private final SettlementService funds;

    public ClaimService(JdbcTemplate db,Transactions tx,ObjectMapper json,SettlementService funds) {
        this.db=db; this.tx=tx; this.json=json; this.funds=funds;
    }
    public record Review(String eventId,String decision,String reviewNote,String evidenceRef,Boolean refundVerified) {}
    public record Outcome(long claimId,String status,boolean replayed) {}
    private record Context(long policyId,long passenger,long reserve,long eventId,String flightStatus,
                           Integer delay,Instant occurred,String policyStatus,Instant effective,Instant expires,
                           JsonNode snapshot,Map<String,Object> existing) {}

    private static Instant instant(Map<String,Object> row,String column) {
        var t=(LocalDateTime)row.get(column);
        return t==null?null:t.toInstant(ZoneOffset.UTC);
    }
    // 同一顺序锁定事实、保单、案件。旧通知只用来定位航班，判责读取当前版本。
    private Context lock(long pid,long fid) {
        Object date=one(db,"航班","SELECT flight_date FROM flight_identity WHERE flight_id=? AND data_source='SIMULATED'",fid).get("flight_date");
        var f=one(db,"运控事件","""
            SELECT f.status,f.arrival_delay_minutes,l.event_id,l.occurred_at
            FROM flight_schedule f JOIN flight_operation_log l
            ON l.flight_id=f.flight_id AND l.version=f.version AND l.status=f.status
            WHERE f.flight_date=? AND f.flight_id=? AND f.data_source='SIMULATED'
                AND f.status IN ('CANCELLED','ARRIVED','DIVERTED') FOR UPDATE
            """,date,fid);
        var p=one(db,"签发保单","""
            SELECT passenger_id,reserve_id,status,effective_at,expires_at,CAST(terms_snapshot AS CHAR) AS terms
            FROM insurance_policy WHERE policy_id=? AND flight_id=? AND status<>'PENDING' FOR UPDATE
            """,pid,fid);
        var claims=db.queryForList("SELECT * FROM insurance_claim WHERE policy_id=? FOR UPDATE",pid);
        JsonNode terms;
        try { terms=json.readTree((String)p.get("terms")); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { terms=null; }
        var original=one(db,"事故时间","""
            SELECT occurred_at FROM flight_operation_log WHERE flight_id=?
            AND status IN ('ARRIVED','CANCELLED','DIVERTED') ORDER BY version LIMIT 1
            """,fid);
        return new Context(pid,number(p,"passenger_id"),number(p,"reserve_id"),number(f,"event_id"),
            (String)f.get("status"),(Integer)f.get("arrival_delay_minutes"),instant(original,"occurred_at"),
            (String)p.get("status"),instant(p,"effective_at"),instant(p,"expires_at"),terms,
            claims.isEmpty()?null:claims.getFirst());
    }
    private ClaimRules.Decision compute(Context c,boolean refund) {
        return ClaimRules.evaluate(c.snapshot,c.policyStatus,c.effective,c.expires,c.occurred,c.flightStatus,c.delay,refund);
    }
    public Outcome assess(long pid,long fid) {
        return tx.run(()->{
            Context c=lock(pid,fid);
            long cid;
            ClaimRules.Decision decision=compute(c,false);
            if (c.existing==null) {
                cid=insert(db,"INSERT INTO insurance_claim(policy_id,event_id,reason_code) VALUES(?,?,'RECEIVED')",pid,c.eventId);
            } else {
                var row=c.existing;
                cid=number(row,"claim_id");
                String prior=(String)row.get("status");
                if (number(row,"event_id")==c.eventId || "PAID".equals(prior) || "REJECTED".equals(prior))
                    return new Outcome(cid,prior,true);
                if ("APPROVED".equals(prior) || "APPEAL_REOPENED".equals(row.get("reason_code"))
                        || "CORRECTION_REVIEW".equals(row.get("reason_code")))
                    decision=new ClaimRules.Decision("PENDING","CORRECTION_REVIEW",BigDecimal.ZERO);
            }
            return recordDecision(c,cid,decision,null,null);
        });
    }
    private Outcome recordDecision(Context c,long cid,ClaimRules.Decision decision,String actor,String note) {
        if (db.update("""
            UPDATE insurance_claim SET event_id=?,status=?,reason_code=?,payout_amount=?,
            reviewer_ref=COALESCE(?,reviewer_ref),review_note=COALESCE(?,review_note)
            WHERE claim_id=? AND status IN ('PENDING','APPROVED')
            """,c.eventId,decision.status(),decision.reason(),decision.amount(),actor,note,cid)!=1)
            throw conflict("案件状态变化，请重新查询");
        return new Outcome(cid,decision.status(),false);
    }
    private Context byClaim(long cid) {
        var link=one(db,"案件","""
            SELECT p.policy_id,p.flight_id FROM insurance_claim c JOIN insurance_policy p USING(policy_id)
            WHERE c.claim_id=?
            """,cid);
        return lock(number(link,"policy_id"),number(link,"flight_id"));
    }
    public Outcome review(long cid,Review r,Actor reviewer) {
        reviewer.allow(Actor.ADMIN);
        String note=text(r.reviewNote(),500);
        if (Boolean.TRUE.equals(r.refundVerified())) text(r.evidenceRef(),256);
        if (r.evidenceRef()!=null) note=text(note+" ["+text(r.evidenceRef(),256)+"]",500);
        require("APPROVED".equals(r.decision()) || "REJECTED".equals(r.decision()),"核验结论不合法");
        String reason=note;
        return tx.run(()->{
            Context c=byClaim(cid);
            if (!"PENDING".equals(c.existing.get("status")) || c.eventId!=id(r.eventId())) throw conflict("请核对待审状态和最新事件");
            var result=compute(c,Boolean.TRUE.equals(r.refundVerified()));
            if (!result.status().equals(r.decision())) throw conflict("核验结论与当前事实及签发条款不符，请先补全运控证据");
            return recordDecision(c,cid,result,reviewer.ref(),reason);
        });
    }
    public String pay(long cid) {
        return tx.run(()->{
            Context c=byClaim(cid);
            var row=c.existing;
            if ("PAID".equals(row.get("status"))) {
                // 幂等重试仍须核对原始流水。异常账户不允许补写第二笔。
                long valid=db.queryForObject("""
                    SELECT COUNT(*) FROM fund_transaction t JOIN passenger_wallet w ON t.wallet_id=w.wallet_id
                    WHERE t.policy_id=? AND t.claim_id=? AND t.reserve_id=? AND w.passenger_id=?
                    AND t.business_type='PAYOUT' AND t.amount=? AND t.currency='CNY' AND t.occurred_at=?
                    """,Long.class,c.policyId,cid,c.reserve,c.passenger,row.get("payout_amount"),row.get("paid_at"));
                if (valid!=1) throw conflict("原赔款流水不一致，请核对账户");
                return "PAID";
            }
            if (!"APPROVED".equals(row.get("status")) || number(row,"event_id")!=c.eventId)
                throw conflict("核准事件已变化，暂停付款");
            var decision=compute(c,false);
            BigDecimal value=(BigDecimal)row.get("payout_amount");
            if (!"APPROVED".equals(decision.status()) || decision.amount().compareTo(value)!=0
                    || !decision.reason().equals(row.get("reason_code"))) throw conflict("赔款与签发快照不符");
            funds.pay(c.policyId,c.passenger,c.reserve,cid,value);
            return "PAID";
        });
    }
}
