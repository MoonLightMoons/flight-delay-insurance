package com.flightdelayinsurance.module.policy.demo;

import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.mapper.PolicyMapper;
import com.flightdelayinsurance.module.policy.service.PolicyService;
import com.fasterxml.jackson.databind.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import java.time.*;
import java.net.URI;
import java.net.http.*;
import java.security.MessageDigest;
import java.util.*;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.conflict;
import static java.nio.charset.StandardCharsets.UTF_8;

@Controller
@Profile("policy-demo")
public class PolicyController {
    private final PolicyMapper dao;
    private final PolicyService service;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public PolicyController(PolicyMapper dao,PolicyService service,JdbcTemplate db,ObjectMapper json) {
        this.dao=dao; this.service=service; this.db=db; this.json=json;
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
    public record Draft(@NotNull @Pattern(regexp="[A-Z0-9_]{1,20}") String productCode,
        @NotBlank @Size(max=40) String productName,@NotNull @Pattern(regexp="[0-9]{1,8}\\.[0-9]{1,8}") String termsVersion,
        String reserveId,@NotNull @Pattern(regexp="[0-9]{1,17}\\.[0-9]{2}") @DecimalMin("0.01") String premiumAmount,
        @NotNull @Pattern(regexp="[0-9]{1,17}\\.[0-9]{2}") @DecimalMin("0.01") String payoutAmount,
        @NotNull @Pattern(regexp="[0-9]{1,17}\\.[0-9]{2}") String cancellationAmount,
        @Min(1) @Max(10080) int cutoffMinutes,@Min(1) @Max(1440) int delayThresholdMinutes,
        @Min(1) @Max(336) int coverageHours,@NotBlank @Size(max=300) String exclusionText) {}

    @PostMapping("/api/insurance-products") @ResponseBody
    public ApiResponse<?> draft(@RequestHeader(value="X-Demo-Admin",required=false) String key,
                                @RequestBody @Valid Draft input) {
        admin(key); id(input.reserveId());
        Map<String,Object> p=json.convertValue(input,new com.fasterxml.jackson.core.type.TypeReference<>(){});
        try { dao.draft(p); }
        catch (DataIntegrityViolationException e) { throw conflict("条款版本已存在或准备金账户无效"); }
        return ApiResponse.success(dao.product(((Number)p.get("productId")).longValue()));
    }
    public record State(String status) {}
    @PatchMapping("/api/insurance-products/{productId}") @ResponseBody
    public ApiResponse<?> change(@RequestHeader(value="X-Demo-Admin",required=false) String key,
                                 @PathVariable String productId,@RequestBody State input) {
        admin(key);
        if (!"ACTIVE".equals(input.status()) && !"INACTIVE".equals(input.status())) throw bad();
        if (dao.change(id(productId),input.status())!=1) throw conflict("找不到可执行此操作的产品");
        return ApiResponse.success(dao.product(id(productId)));
    }
    public record Buy(String flightId,String productId) {}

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
        var flights=db.queryForList("""
            SELECT CAST(i.flight_id AS CHAR) flightId,CONCAT(c.bts_carrier_code,i.flight_number) flightNo,
            a.airport_code origin,b.airport_code destination,a.airport_name originName,b.airport_name destinationName,
            DATE_FORMAT(i.scheduled_departure_local,'%Y-%m-%d %H:%i') departure,
            LPAD(s.scheduled_arrival_hhmm,4,'0') arrival
            FROM flight_identity i JOIN carrier c ON c.carrier_id=i.carrier_id
            JOIN airport a ON a.airport_id=i.origin_airport_id JOIN airport b ON b.airport_id=i.destination_airport_id
            JOIN flight_schedule s ON s.flight_id=i.flight_id AND s.flight_date=i.flight_date
            WHERE i.data_source='SIMULATED' AND s.status='SCHEDULED' ORDER BY i.flight_id LIMIT 50
            """);
        var account=db.queryForMap("""
            SELECT p.display_name AS name, CAST(w.balance_amount AS CHAR) AS balance,
            CAST(r.balance_amount AS CHAR) AS reserve,
            (SELECT COUNT(*) FROM fund_transaction f WHERE f.wallet_id=w.wallet_id AND f.business_type='PREMIUM') AS entries
            FROM passenger p JOIN passenger_wallet w USING(passenger_id)
            JOIN insurance_reserve r ON r.reserve_id=1 WHERE p.passenger_id=?
            """,uid());
        return ApiResponse.success(Map.of("flights",flights,"account",account));
    }

    public record Question(String question,String productId,String policyId) {}
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    @PostMapping("/api/policy-questions") @ResponseBody
    public ApiResponse<?> ask(@RequestBody Question q) {
        if (q.question()==null || q.question().isBlank() || q.question().length()>160 ||
            (q.productId()==null)==(q.policyId()==null)) throw bad();
        Object terms=q.policyId()==null ? dao.product(id(q.productId())) : service.detail(uid(),id(q.policyId())).get("termsSnapshot");
        if (terms==null) throw new BusinessException(HttpStatus.NOT_FOUND,"条款不存在");
        var t=json.valueToTree(terms);
        // 白名单，只发产品配置，隔离旅客、航班和资金账户信息。
        var data=json.createObjectNode().put("question",q.question());
        for (String field : List.of("productCode","productName","termsVersion","premiumAmount","payoutAmount",
                "delayThresholdMinutes","cancellationAmount","cutoffMinutes","coverageHours","exclusionText"))
            data.set(field,t.get(field));
        try {
            var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:18084/ask")).timeout(Duration.ofSeconds(45))
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(data.toString())).build();
            var res=client.send(req,HttpResponse.BodyHandlers.ofString());
            if (res.statusCode()==200) return ApiResponse.success(json.readTree(res.body()));
            if (res.statusCode()==429) throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS,"问答正在处理其他请求");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (java.io.IOException ignored) {}
        throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"条款服务暂不可用，仍可查看保单快照");
    }
}
