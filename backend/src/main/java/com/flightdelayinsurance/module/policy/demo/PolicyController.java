package com.flightdelayinsurance.module.policy.demo;

import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.mapper.PolicyMapper;
import com.flightdelayinsurance.module.policy.rag.PolicyQuestionService;
import com.flightdelayinsurance.module.policy.service.PolicyService;
import com.fasterxml.jackson.databind.*;
import jakarta.validation.Valid;
import com.flightdelayinsurance.module.policy.service.PolicyInquiry;
import com.flightdelayinsurance.module.policy.PolicyInput.*;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import java.time.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.security.MessageDigest;
import java.util.*;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.conflict;
import static java.nio.charset.StandardCharsets.UTF_8;

@Controller
@Profile("!business & policy-demo")
public class PolicyController {
    private final PolicyMapper dao;
    private final PolicyService service;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final PolicyQuestionService questions;

    public PolicyController(PolicyMapper dao,PolicyService service,JdbcTemplate db,ObjectMapper json,
                            PolicyQuestionService questions) {
        this.dao=dao; this.service=service; this.db=db; this.json=json; this.questions=questions;
    }
    // 仅限回环演示，正式接入时由 S1-01 认证主体提供，绝不从请求体接收 passengerId。
    private long uid() { return 1L; }
    private void admin(String key) {
        String expected=System.getenv("POLICY_ADMIN_KEY");
        if (expected==null || expected.isBlank() || key==null ||
            !MessageDigest.isEqual(expected.getBytes(UTF_8),key.getBytes(UTF_8)))
            throw new BusinessException(HttpStatus.FORBIDDEN,"需要产品管理员身份");
    }
    private static BusinessException bad() { return new BusinessException(HttpStatus.BAD_REQUEST,"请检查编号、参数范围和请求格式"); }
    private static long id(String s) {
        try { if (s!=null && s.matches("[1-9][0-9]{0,18}")) return Long.parseLong(s); }
        catch (NumberFormatException ignored) {}
        throw bad();
    }
    private static long offset(int page,int size) {
        if (page<1 || size<1 || size>100) throw bad();
        return ((long)page-1)*size;
    }
    @GetMapping("/policies")
    public String view() { return "forward:/index.html"; }

    @GetMapping("/api/insurance-products") @ResponseBody
    public ApiResponse<?> products(@RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int pageSize) {
        return ApiResponse.success(Map.of("items",dao.products(offset(page,pageSize),pageSize),
                "page",page,"pageSize",pageSize,"total",dao.onSale()));
    }
    @PostMapping("/api/insurance-products") @ResponseBody
    public ApiResponse<?> draft(@RequestHeader(value="X-Demo-Admin",required=false) String key,
                                @RequestBody @Valid Draft input) {
        admin(key); id(input.reserveId());
        Map<String,Object> p=json.convertValue(input,new com.fasterxml.jackson.core.type.TypeReference<>(){});
        try { dao.draft(p); }
        catch (DataIntegrityViolationException e) { throw conflict("条款版本已存在或准备金账户无效"); }
        return ApiResponse.success(dao.product(((Number)p.get("productId")).longValue()));
    }
    @PatchMapping("/api/insurance-products/{productId}") @ResponseBody
    public ApiResponse<?> change(@RequestHeader(value="X-Demo-Admin",required=false) String key,
                                 @PathVariable String productId,@RequestBody State input) {
        admin(key);
        if (!"ACTIVE".equals(input.status()) && !"INACTIVE".equals(input.status())) throw bad();
        if (dao.change(id(productId),input.status())!=1) throw conflict("找不到可执行此操作的产品");
        return ApiResponse.success(dao.product(id(productId)));
    }

    @PostMapping("/api/policies") @ResponseBody
    public ApiResponse<?> issue(@RequestBody Buy input,@RequestHeader("Idempotency-Key") String key) {
        if (!key.matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw bad();
        return ApiResponse.success(service.issue(uid(),id(input.flightId()),id(input.productId()),key.toLowerCase(Locale.ROOT)));
    }
    @GetMapping("/api/policies/{policyId}") @ResponseBody
    public ApiResponse<?> detail(@PathVariable String policyId) {
        return ApiResponse.success(service.detail(uid(),id(policyId)));
    }
    @GetMapping("/api/policies") @ResponseBody
    public ApiResponse<?> list(@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize,
            @RequestParam(required=false) LocalDate dateFrom,@RequestParam(required=false) LocalDate dateTo,
            @RequestParam(defaultValue="createdAt") String sortBy,@RequestParam(defaultValue="desc") String sortOrder) {
        if (!"createdAt".equals(sortBy) || !Set.of("asc","desc").contains(sortOrder) ||
            (dateFrom!=null && dateTo!=null && !dateFrom.isBefore(dateTo))) throw bad();
        var args=new HashMap<String,Object>();
        args.put("start",dateFrom); args.put("end",dateTo); args.put("uid",uid());
        args.put("asc","asc".equals(sortOrder)); args.put("offset",offset(page,pageSize)); args.put("size",pageSize);
        return ApiResponse.success(Map.of("items",dao.history(args),"total",dao.count(args),"page",page,"pageSize",pageSize));
    }
    @GetMapping("/api/policy-demo") @ResponseBody
    public ApiResponse<?> demo() {
        var flights=PolicyFlights.available(db);
        var account=db.queryForMap("""
            SELECT p.display_name AS name, CAST(w.balance_amount AS CHAR) AS balance,
            CAST(r.balance_amount AS CHAR) AS reserve,
            (SELECT COUNT(*) FROM fund_transaction f WHERE f.wallet_id=w.wallet_id AND f.business_type='PREMIUM') AS entries
            FROM passenger p JOIN passenger_wallet w USING(passenger_id)
            JOIN insurance_reserve r ON r.reserve_id=1 WHERE p.passenger_id=?
            """,uid());
        return ApiResponse.success(Map.of("flights",flights,"account",account));
    }

    @PostMapping("/api/policy-questions") @ResponseBody
    public ApiResponse<?> ask(@RequestBody Question q) {
        return ApiResponse.success(questions.ask(questionData(q)));
    }

    ObjectNode questionData(Question q) {
        return PolicyInquiry.buildQuestion(json,dao,service,uid(),q);
    }
}
