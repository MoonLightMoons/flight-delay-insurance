package com.flightdelayinsurance.module.claim;

import com.flightdelayinsurance.common.Transactions;
import com.flightdelayinsurance.module.system.Actor;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static com.flightdelayinsurance.common.Inputs.*;
import static com.flightdelayinsurance.common.Sql.*;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.conflict;

@Service
@Profile("business")
public class AppealService {
    private final JdbcTemplate db;
    private final Transactions tx;
    public AppealService(JdbcTemplate db,Transactions tx) { this.db=db;this.tx=tx; }
    public record Submission(String reason,String evidenceRef) {}
    public record Review(String status,String reviewNote) {}
    private static String hash(String reason,String evidence) {
        try {
            var sha=MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest((reason.length()+"|"+reason+evidence).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    public Map<String,Object> submit(long cid,String request,Submission s,Actor actor) {
        long uid=actor.passenger();
        String reason=text(s.reason(),500);
        String evidence=s.evidenceRef()==null?"":s.evidenceRef().strip();
        require(evidence.length()<=256,"凭据编号最多 256 字");
        String digest=hash(reason,evidence);
        return tx.run(()->{
            var claim=one(db,"本人案件","""
                SELECT c.status FROM insurance_claim c JOIN insurance_policy p USING(policy_id)
                WHERE c.claim_id=? AND p.passenger_id=? FOR UPDATE
                """,cid,uid);
            var prior=db.queryForList("SELECT appeal_id,request_hash,status FROM claim_appeal WHERE claim_id=? AND request_id=?",cid,request);
            if (!prior.isEmpty()) {
                var row=prior.getFirst();
                if (!digest.equals(row.get("request_hash"))) throw conflict("同一请求号对应不同申诉内容");
                return Map.of("appealId",""+row.get("appeal_id"),"claimId",""+cid,"status",row.get("status"));
            }
            if (!"REJECTED".equals(claim.get("status"))) throw conflict("仅拒赔案件可申诉");
            long aid=insert(db,"INSERT INTO claim_appeal(claim_id,request_id,request_hash,reason,evidence_ref) VALUES(?,?,?,?,?)",
                            cid,request,digest,reason,evidence.isEmpty()?null:evidence);
            return Map.of("appealId",""+aid,"claimId",""+cid,"status","SUBMITTED");
        });
    }
    public Map<String,Object> review(long aid,Review body,Actor actor) {
        actor.allow(Actor.ADMIN);
        String state=body.status();
        require(state!=null && Set.of("REVIEWING","ACCEPTED","REJECTED").contains(state),"申诉审核状态无效");
        return tx.run(()->{
            long cid=number(one(db,"申诉","SELECT claim_id FROM claim_appeal WHERE appeal_id=?",aid),"claim_id");
            var claim=one(db,"案件","SELECT status FROM insurance_claim WHERE claim_id=? FOR UPDATE",cid);
            if (!"REJECTED".equals(claim.get("status"))) throw conflict("案件状态已变更");
            int changed;
            if ("REVIEWING".equals(state)) {
                changed=db.update("""
                    UPDATE claim_appeal SET status='REVIEWING',reviewer_ref=? WHERE appeal_id=? AND status='SUBMITTED'
                    """,actor.ref(),aid);
            } else {
                changed=db.update("""
                    UPDATE claim_appeal SET status=?,review_note=?,reviewed_at=UTC_TIMESTAMP(3)
                    WHERE appeal_id=? AND reviewer_ref=? AND status='REVIEWING'
                    """,state,text(body.reviewNote(),500),aid,actor.ref());
            }
            if (changed!=1) throw conflict("申诉状态或认领人已变更");
            boolean reopen="ACCEPTED".equals(state);
            if (reopen && db.update("""
                UPDATE insurance_claim SET status='PENDING',reason_code='APPEAL_REOPENED'
                WHERE claim_id=? AND status='REJECTED'
                """,cid)!=1) throw conflict("案件重开失败");
            return Map.of("appealId",""+aid,"claimId",""+cid,"status",state,"claimStatus",reopen?"PENDING":"REJECTED");
        });
    }
}
