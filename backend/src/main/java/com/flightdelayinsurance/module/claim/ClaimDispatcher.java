package com.flightdelayinsurance.module.claim;

import java.util.*;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.flight.FlightRules;
import org.slf4j.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static com.flightdelayinsurance.common.Sql.*;

@Service
@Profile("business")
public class ClaimDispatcher {
    private static final Logger log=LoggerFactory.getLogger(ClaimDispatcher.class);
    private final JdbcTemplate db;
    private final ClaimService claims;
    public ClaimDispatcher(JdbcTemplate db,ClaimService claims) { this.db=db; this.claims=claims; }

    public Map<String,Object> afterCommit(long event) {
        try { return dispatch(event); }
        catch (RuntimeException err) {
            log.warn("运控已提交，事件 {} 待补偿 {}",event,err.getClass().getSimpleName());
            return Map.of("eventId",""+event,"pending",true);
        }
    }
    public Map<String,Object> dispatch(long event) {
        var logEntry=one(db,"运控日志","SELECT flight_id,status FROM flight_operation_log WHERE event_id=?",event);
        long fid=number(logEntry,"flight_id");
        if (!FlightRules.TERMINAL.contains(logEntry.get("status"))) return Map.of("eventId",""+event,"processed",0);
        var task=one(db,"理赔任务","SELECT after_policy_id,completed FROM claim_dispatch WHERE event_id=?",event);
        boolean complete=Boolean.TRUE.equals(task.get("completed")) || "1".equals(String.valueOf(task.get("completed")));
        long cursor=complete?0:number(task,"after_policy_id");
        var ids=db.queryForList("""
            SELECT policy_id FROM insurance_policy WHERE flight_id=? AND policy_id>? AND status<>'PENDING'
            ORDER BY policy_id LIMIT 101
            """,Long.class,fid,cursor);
        int seen=0, replayed=0, unpaid=0;
        for (long id:ids) {
            if (seen>=100) break;
            var result=claims.assess(id,fid);
            if (result.replayed()) replayed++;
            if ("APPROVED".equals(result.status()) && !"PAID".equals(tryPay(result.claimId()))) unpaid++;
            seen++;
        }
        boolean more=ids.size()>100;
        if (!complete) db.update("""
            UPDATE claim_dispatch SET after_policy_id=?,completed=?,next_attempt=UTC_TIMESTAMP(3)
            WHERE event_id=? AND after_policy_id=? AND completed=0
            """,seen==0?cursor:ids.get(seen-1),!more,event,cursor);
        return Map.of("eventId",""+event,"processed",seen,"replayed",replayed,
                    "awaitingPayment",unpaid,"pending",more && !complete);
    }
    public String tryPay(long cid) {
        try { return claims.pay(cid); }
        catch (BusinessException e) {
            log.warn("案件 {} 尚未入账，待核对 {}",cid,e.getStatus());
            return "APPROVED";
        }
    }
    public void compensate() {
        for (long event:db.queryForList("""
            SELECT event_id FROM claim_dispatch WHERE completed=0 AND next_attempt<=UTC_TIMESTAMP(3)
            ORDER BY next_attempt,event_id LIMIT 10
            """,Long.class)) {
            db.update("UPDATE claim_dispatch SET next_attempt=UTC_TIMESTAMP(3)+INTERVAL 30 SECOND WHERE event_id=?",event);
            afterCommit(event);
        }
        for (long cid:db.queryForList("""
            SELECT claim_id FROM insurance_claim WHERE status='APPROVED' ORDER BY updated_at,claim_id LIMIT 30
            """,Long.class)) {
            try { claims.pay(cid); }
            catch (RuntimeException e) {
                log.warn("付款 {} 等待重试 {}",cid,e.getClass().getSimpleName());
                db.update("UPDATE insurance_claim SET updated_at=UTC_TIMESTAMP(3) WHERE claim_id=? AND status='APPROVED'",cid);
            }
        }
    }
}
