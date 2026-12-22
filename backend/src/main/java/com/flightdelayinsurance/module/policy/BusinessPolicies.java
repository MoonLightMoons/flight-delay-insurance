package com.flightdelayinsurance.module.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.flightdelayinsurance.common.Page;
import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.module.policy.service.PolicyInquiry;
import com.flightdelayinsurance.module.policy.rag.PolicyQuestionService;
import com.flightdelayinsurance.module.policy.mapper.PolicyMapper;
import com.flightdelayinsurance.module.policy.service.PolicyService;
import com.flightdelayinsurance.module.system.Actor;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.util.*;
import static com.flightdelayinsurance.common.Inputs.*;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.conflict;
import static com.flightdelayinsurance.module.system.Actor.*;

@RestController
@Profile("business")
@RequestMapping("/api")
public class BusinessPolicies {
    private final PolicyMapper mapper;
    private final PolicyService policies;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final PolicyQuestionService questions;
    public BusinessPolicies(PolicyMapper mapper,PolicyService policies,JdbcTemplate db,ObjectMapper json,PolicyQuestionService questions) {
        this.mapper=mapper; this.policies=policies; this.db=db; this.json=json; this.questions=questions;
    }
    @GetMapping("/insurance-products")
    public ApiResponse<?> products(@RequestAttribute Actor actor,Page page,@RequestParam(required=false) String status) {
        actor.allow(PASSENGER,ADMIN);
        if (!actor.admin() || "ACTIVE".equals(status)) {
            if (status!=null && !"ACTIVE".equals(status)) throw forbidden();
            return ApiResponse.success(page.result(mapper.products(page.offset(),page.pageSize()),mapper.onSale()));
        }
        if (status!=null) require(Set.of("DRAFT","INACTIVE").contains(status),"产品状态无效");
        return ApiResponse.success(page.query(db,PolicyMapper.COLUMNS,
            "FROM insurance_product WHERE (? IS NULL OR status=?)","product_id",status,status));
    }
    @PostMapping("/insurance-products")
    @Transactional
    public ApiResponse<?> create(@RequestAttribute Actor actor,@Valid @RequestBody PolicyInput.Draft draft) {
        actor.allow(ADMIN);
        id(draft.reserveId());
        Map<String,Object> values=json.convertValue(draft,new TypeReference<>(){});
        if (mapper.draft(values)!=1) throw conflict("产品创建失败");
        return ApiResponse.success(mapper.product(((Number)values.get("productId")).longValue()));
    }
    @PatchMapping("/insurance-products/{productId}")
    @Transactional
    public ApiResponse<?> change(@RequestAttribute Actor actor,@PathVariable String productId,
                                 @RequestBody PolicyInput.State body) {
        actor.allow(ADMIN);
        long pid=id(productId);
        require("INACTIVE".equals(body.status()) || "ACTIVE".equals(body.status()),"仅支持上架或下架");
        if (mapper.change(pid,body.status())!=1) throw conflict("产品版本或状态不允许此操作");
        return ApiResponse.success(mapper.product(pid));
    }
    @PostMapping("/policies")
    public ApiResponse<?> issue(@RequestAttribute Actor actor,@RequestHeader("Idempotency-Key") String requestId,
                                @RequestBody PolicyInput.Buy buy) {
        return ApiResponse.success(policies.issue(actor.passenger(),id(buy.flightId()),id(buy.productId()),key(requestId)));
    }
    @GetMapping("/policies/{policyId}")
    public ApiResponse<?> detail(@RequestAttribute Actor actor,@PathVariable String policyId) {
        actor.allow(PASSENGER,ADMIN);
        long pid=id(policyId);
        return ApiResponse.success(actor.admin()?policies.detailForAdmin(pid):policies.detail(actor.passenger(),pid));
    }
    @GetMapping("/policies")
    public ApiResponse<?> list(@RequestAttribute Actor actor,Page page,@RequestParam(required=false) String status,
        @RequestParam(required=false) LocalDate dateFrom,@RequestParam(required=false) LocalDate dateTo,
        @RequestParam(defaultValue="createdAt") String sortBy,@RequestParam(defaultValue="desc") String sortOrder) {
        actor.allow(PASSENGER,ADMIN);
        require("createdAt".equals(sortBy) && Set.of("asc","desc").contains(sortOrder),"排序字段或方向无效");
        require(dateFrom==null || dateTo==null || dateFrom.isBefore(dateTo),"日期范围无效");
        require(status==null || Set.of("PENDING","ACTIVE","EXPIRED","CANCELLED").contains(status),"保单状态无效");
        var args=new HashMap<String,Object>();
        if (!actor.admin()) args.put("uid",actor.passenger());
        args.put("start",dateFrom); args.put("end",dateTo); args.put("status",status);
        args.put("asc","asc".equals(sortOrder)); args.put("offset",page.offset()); args.put("size",page.pageSize());
        return ApiResponse.success(page.result(mapper.history(args),mapper.count(args)));
    }
    @PostMapping("/policy-questions")
    public ApiResponse<?> ask(@RequestAttribute Actor actor,@RequestBody PolicyInput.Question q) {
        return ApiResponse.success(questions.ask(PolicyInquiry.buildQuestion(json,mapper,policies,actor.passenger(),q)));
    }

    public com.fasterxml.jackson.databind.JsonNode converse(Actor actor,PolicyInput.Question q,
            java.util.List<String> history,java.util.function.Consumer<Object> send) {
        return questions.ask(PolicyInquiry.buildQuestion(json,mapper,policies,actor.passenger(),q),history,send);
    }
}
