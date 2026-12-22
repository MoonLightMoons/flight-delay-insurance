package com.flightdelayinsurance.module.policy.service;

import com.flightdelayinsurance.module.policy.PolicyInput.Question;
import com.flightdelayinsurance.module.policy.mapper.PolicyMapper;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import static com.flightdelayinsurance.common.Inputs.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.flightdelayinsurance.common.exception.BusinessException;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.Map;

/** 问答上下文只使用已校验的本人保单或在售条款，由进程内 Java 问答服务处理。 */
public final class PolicyInquiry {
    private PolicyInquiry() {}

    public static boolean covered(Map<String,Object> policy, String occurredAt) {
        if (!("ACTIVE".equals(policy.get("status")) || "EXPIRED".equals(policy.get("status")))
                || occurredAt==null || policy.get("effectiveAt")==null || policy.get("expiresAt")==null) return false;
        var at=Instant.parse(occurredAt);
        return !at.isBefore(Instant.parse((String)policy.get("effectiveAt")))
                && at.isBefore(Instant.parse((String)policy.get("expiresAt")));
    }

    public static ObjectNode buildQuestion(ObjectMapper json,PolicyMapper dao,PolicyService service,
                                           long passengerId,Question q) {
        if (q.question()==null || q.question().isBlank() || q.question().length()>160 ||
            (q.productId()==null)==(q.policyId()==null) || q.policyId()!=null && q.flightId()!=null) throw bad("请选择在售产品或本人保单并输入有效问题");

        // 保单只接受本人查询。航班编号、条款和保障期均取自这张保单。
        var policy=q.policyId()==null ? null : service.detail(passengerId,id(q.policyId()));
        Object terms=policy==null ? dao.questionProduct(id(q.productId())) : policy.get("termsSnapshot");
        if (terms==null) throw new BusinessException(HttpStatus.NOT_FOUND,"条款不存在");
        JsonNode t=json.valueToTree(terms);
        if (policy==null && !"ACTIVE".equals(t.path("status").asText())) throw missing("在售条款");
        var data=json.createObjectNode().put("question",q.question());
        for (String field : List.of("productCode","productName","termsVersion","premiumAmount","payoutAmount",
                "delayThresholdMinutes","cancellationAmount","cutoffMinutes","coverageHours","exclusionText"))
            data.set(field,t.get(field));

        String fid=policy==null ? q.flightId() : (String)policy.get("flightId");
        if (fid==null) return data;
        var flight=dao.questionFlight(id(fid),policy!=null);
        if (flight==null) throw new BusinessException(HttpStatus.NOT_FOUND,"查无对应航班");
        data.set("origin",json.valueToTree(flight.get("origin")));
        data.set("destination",json.valueToTree(flight.get("destination")));
        var context=data.putObject("context").put("source",policy==null?"PRODUCT":"POLICY")
                .put("flightStatus",(String)flight.get("flightStatus"));
        if (policy!=null) {
            var claim=dao.questionClaim(id(q.policyId()),passengerId);
            if (claim!=null) data.set("claim",json.valueToTree(claim));
            context.put("policyStatus",(String)policy.get("status"));
            context.put("coveredEvent",PolicyInquiry.covered(policy,(String)flight.get("occurredAt")));
            if (flight.get("arrivalDelayMinutes") instanceof Number n)
                context.put("arrivalDelayMinutes",n.intValue());
        } else if ("SCHEDULED".equals(flight.get("flightStatus"))) {
            var departure=PolicyRule.utc((String)flight.get("departureLocal"),(String)flight.get("timeZone"));
            context.put("departureUtc",departure.toString());
        }
        return data;
    }
}
