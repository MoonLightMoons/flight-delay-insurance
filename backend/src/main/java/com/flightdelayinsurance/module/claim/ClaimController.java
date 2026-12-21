package com.flightdelayinsurance.module.claim;

import java.util.*;
import com.flightdelayinsurance.common.Page;
import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.module.system.Actor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import static com.flightdelayinsurance.common.api.ApiResponse.success;
import static com.flightdelayinsurance.common.Inputs.*;
import static com.flightdelayinsurance.common.Sql.*;
import static com.flightdelayinsurance.module.system.Actor.*;

@RestController
@Profile("business")
@RequestMapping("/api")
public class ClaimController {
    private final JdbcTemplate db;
    private final ClaimService service;
    private final ClaimDispatcher dispatcher;
    private final AppealService appeals;
    private static final String FIELDS="""
        CAST(c.claim_id AS CHAR) claimId,CAST(c.policy_id AS CHAR) policyId,CAST(c.event_id AS CHAR) eventId,
        CAST(p.flight_id AS CHAR) flightId,c.status,c.reason_code reasonCode,CAST(c.payout_amount AS CHAR) payoutAmount,
        p.currency,DATE_FORMAT(c.paid_at,'%Y-%m-%dT%H:%i:%s.%fZ') paidAt,
        DATE_FORMAT(c.created_at,'%Y-%m-%dT%H:%i:%s.%fZ') createdAt
        """;
    private static final String CHANGED="""
        EXISTS(SELECT 1 FROM flight_operation_log h WHERE h.flight_id=p.flight_id
               AND h.version>(SELECT old_event.version FROM flight_operation_log old_event WHERE old_event.event_id=c.event_id))
        """;
    // 每个航班至多返回一次，先筛出有多个版本的航班，避免逐案查事件。
    static final String CORRECTIONS="""
        FROM (SELECT flight_id,MAX(version) latest FROM flight_operation_log
              GROUP BY flight_id HAVING COUNT(*)>1) v
        STRAIGHT_JOIN insurance_policy p ON p.flight_id=v.flight_id
        STRAIGHT_JOIN insurance_claim c ON c.policy_id=p.policy_id
        STRAIGHT_JOIN flight_operation_log old_event ON old_event.event_id=c.event_id
        """;
    private static final String SOURCE=" FROM insurance_claim c JOIN insurance_policy p ON p.policy_id=c.policy_id ";
    public ClaimController(JdbcTemplate db,ClaimService service,ClaimDispatcher dispatcher,AppealService appeals) {
        this.db=db;this.service=service;this.dispatcher=dispatcher;this.appeals=appeals;
    }
    private String scope(Actor actor,List<Object> args) {
        actor.allow(PASSENGER,ADMIN);
        if (actor.admin()) return " WHERE 1=1";
        args.add(actor.passenger());return " WHERE p.passenger_id=?";
    }
    @GetMapping("/claims")
    public ApiResponse<?> list(@RequestAttribute Actor actor,Page page,
            @RequestParam(required=false) String policyId,@RequestParam(required=false) String status,
            @RequestParam(defaultValue="false") boolean changedOnly) {
        var args=new ArrayList<Object>();
        String where=scope(actor,args);
        if (changedOnly) { actor.allow(ADMIN); where+=" AND v.latest>old_event.version"; }
        if (policyId!=null) { where+=" AND c.policy_id=?"; args.add(id(policyId)); }
        if (status!=null) {
            require(Set.of("PENDING","REJECTED","APPROVED","PAID").contains(status),"案件状态无效");
            where+=" AND c.status=?"; args.add(status);
        }
        // 非空外键保证每个案件恰好对应一张保单。旅客归属、事件变更过滤仍依赖 p。
        String source=changedOnly ? CORRECTIONS : SOURCE;
        String countSource=actor.admin() && !changedOnly ? " FROM insurance_claim c " : source;
        return success(page.queryWithCount(db,FIELDS+","+(changedOnly?"TRUE":CHANGED)+" AS newerEvent",source+where,
            countSource+where,"c.claim_id DESC",args.toArray()));
    }
    @GetMapping("/claims/{claimId}")
    public ApiResponse<?> detail(@RequestAttribute Actor actor,@PathVariable String claimId) {
        var args=new ArrayList<Object>();
        String from=SOURCE+" JOIN flight_operation_log l ON l.event_id=c.event_id "+scope(actor,args);
        args.add(id(claimId));
        return success(one(db,"案件","SELECT "+FIELDS+","+CHANGED+" AS newerEvent"+"""
            ,p.terms_snapshot->>'$.termsVersion' termsVersion,p.terms_snapshot->>'$.delayThresholdMinutes' delayThresholdMinutes,
            l.status flightStatus,l.change_detail->>'$.arrivalDelayMinutes' arrivalDelayMinutes,l.version,
            (SELECT MAX(h.version) FROM flight_operation_log h WHERE h.flight_id=p.flight_id) latestVersion,
            DATE_FORMAT(l.occurred_at,'%Y-%m-%dT%H:%i:%s.%fZ') occurredAt
            """+from+" AND c.claim_id=?",args.toArray()));
    }
    public record Notification(String eventId) {}
    @PostMapping("/internal/claim-events")
    public ApiResponse<?> replay(@RequestAttribute Actor actor,@RequestBody Notification notification) {
        actor.allow(OPS,ADMIN);
        return success(dispatcher.dispatch(id(notification.eventId())));
    }
    @PatchMapping("/claims/{claimId}")
    public ApiResponse<?> audit(@RequestAttribute Actor actor,@PathVariable String claimId,@RequestBody ClaimService.Review review) {
        var outcome=service.review(id(claimId),review,actor);
        if ("APPROVED".equals(outcome.status())) dispatcher.tryPay(outcome.claimId());
        return detail(actor,claimId);
    }
    @PostMapping("/claims/{claimId}/settlements")
    public ApiResponse<?> pay(@RequestAttribute Actor actor,@PathVariable String claimId) {
        actor.allow(ADMIN);
        service.pay(id(claimId));
        return detail(actor,claimId);
    }
    @PostMapping("/claims/{claimId}/appeals")
    public ApiResponse<?> submit(@RequestAttribute Actor actor,@PathVariable String claimId,
            @RequestHeader("Idempotency-Key") String requestId,@RequestBody AppealService.Submission body) {
        return success(appeals.submit(id(claimId),key(requestId),body,actor));
    }
    @GetMapping("/appeals")
    public ApiResponse<?> appeals(@RequestAttribute Actor actor,Page page,
            @RequestParam(required=false) String claimId,@RequestParam(required=false) String status) {
        var args=new ArrayList<Object>();
        String from=SOURCE+" JOIN claim_appeal a ON c.claim_id=a.claim_id "+scope(actor,args);
        if (claimId!=null) { from+=" AND a.claim_id=?"; args.add(id(claimId)); }
        if (status!=null) {
            require(Set.of("SUBMITTED","REVIEWING","ACCEPTED","REJECTED").contains(status),"申诉状态无效");
            from+=" AND a.status=?"; args.add(status);
        }
        return success(page.query(db,"""
            CAST(a.appeal_id AS CHAR) appealId,CAST(a.claim_id AS CHAR) claimId,a.reason,a.evidence_ref evidenceRef,
            a.status,a.review_note reviewNote,DATE_FORMAT(a.submitted_at,'%Y-%m-%dT%H:%i:%s.%fZ') submittedAt,
            DATE_FORMAT(a.reviewed_at,'%Y-%m-%dT%H:%i:%s.%fZ') reviewedAt
            """,from,"a.appeal_id DESC",args.toArray()));
    }
    @PatchMapping("/appeals/{appealId}")
    public ApiResponse<?> review(@RequestAttribute Actor actor,@PathVariable String appealId,
            @RequestBody AppealService.Review body) {
        return success(appeals.review(id(appealId),body,actor));
    }
}
