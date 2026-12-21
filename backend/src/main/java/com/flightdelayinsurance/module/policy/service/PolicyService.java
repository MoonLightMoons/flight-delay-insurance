package com.flightdelayinsurance.module.policy.service;

import java.math.BigDecimal;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.mapper.PolicyMapper;
import org.springframework.http.HttpStatus;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import static java.nio.charset.StandardCharsets.UTF_8;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.*;

@Service
@Profile({"policy-demo","business"})
public class PolicyService {
    private final PolicyMapper dao;
    private final PremiumPort finance;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    public PolicyService(PolicyMapper dao, PremiumPort finance, ObjectMapper json, PlatformTransactionManager tm) {
        this.dao=dao; this.finance=finance; this.json=json;
        tx=new TransactionTemplate(tm);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(6);
    }
    private String hash(long fid,long product) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((fid+"|"+product).getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public Map<String,Object> detail(long uid,long pid) {
        return decodeSnapshot(dao.detail(uid,pid));
    }
    public Map<String,Object> detailForAdmin(long pid) {
        return decodeSnapshot(dao.detailForAdmin(pid));
    }
    private Map<String,Object> decodeSnapshot(Map<String,Object> result) {
        if (result==null) throw new BusinessException(HttpStatus.NOT_FOUND,"查无此保单");
        try { result.put("termsSnapshot",json.readTree(result.get("termsSnapshot").toString())); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
        return result;
    }
    // 只合并同一旅客、同一请求号且参数完全相同的在途请求。跨实例仍由数据库裁决。
    private record Purchase(long uid,long fid,long product,String key) {}
    private final ConcurrentMap<Purchase,CompletableFuture<Map<String,Object>>> issuing=new ConcurrentHashMap<>();

    public Map<String,Object> issue(long uid,long fid,long product,String key) {
        var purchase=new Purchase(uid,fid,product,key);
        var mine=new CompletableFuture<Map<String,Object>>();
        var owner=issuing.putIfAbsent(purchase,mine);
        if (owner!=null) return awaitIssue(owner);
        try {
            // TransactionTemplate 返回时已经提交。失败时通知所有等待者，下一次允许重新执行。
            var result=issueTransaction(uid,fid,product,key);
            mine.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            mine.completeExceptionally(failure);
            throw failure;
        } finally {
            issuing.remove(purchase,mine);
        }
    }

    private Map<String,Object> awaitIssue(CompletableFuture<Map<String,Object>> owner) {
        try {
            var copy=new LinkedHashMap<>(owner.get(8,TimeUnit.SECONDS));
            if (copy.get("termsSnapshot") instanceof JsonNode snapshot)
                copy.put("termsSnapshot",snapshot.deepCopy());
            return copy;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) throw failure;
            if (e.getCause() instanceof Error error) throw error;
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException ignored) {
            // 等待超时不取消先到的事务，客户端可用原请求号核对结果。
        }
        throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"投保结果待确认，请使用原请求号重试");
    }

    Map<String,Object> issueTransaction(long uid,long fid,long product,String key) {
        for (int attempt=1; ;attempt++) {
            try { return tx.execute(s -> issueOnce(uid,fid,product,key)); }
            catch (DuplicateKeyException e) { throw conflict("同一旅客同一航班仅限一份保单"); }
            catch (PessimisticLockingFailureException e) {
                if (attempt>=3) throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"系统忙，请使用原请求号重试");
            } catch (DataAccessException e) {
                org.slf4j.LoggerFactory.getLogger(PolicyService.class).error("投保写入异常 {}",e.getClass().getSimpleName());
                throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR,"投保处理失败，请核实原请求结果");
            }
        }
    }
    private Map<String,Object> issueOnce(long uid,long fid,long product,String key) {
        if (!"ACTIVE".equals(dao.lockPassenger(uid))) throw new BusinessException(HttpStatus.FORBIDDEN,"旅客未启用");
        String digest=hash(fid,product);
        var prior=dao.previous(uid,key);
        if (prior!=null) {
            if (!digest.equals(prior.get("requestHash"))) throw conflict("同一请求号对应了不同航班或产品");
            return detail(uid,((Number)prior.get("policyId")).longValue());
        }
        if (dao.existing(uid,fid)!=null) throw conflict("本航班已投保，请查看原保单");
        var p=dao.product(product);
        if (p==null) throw new BusinessException(HttpStatus.NOT_FOUND,"产品不存在");
        var flight=dao.flight(fid);
        if (flight==null) throw new BusinessException(HttpStatus.NOT_FOUND,"未找到可投保模拟航班");
        String status=dao.flightStatus((String)flight.get("flightDate"),fid);
        Instant dep=utc((String)flight.get("departureLocal"),(String)flight.get("timeZone"));
        int mins=(int)p.get("cutoffMinutes");
        LocalDateTime now=dao.now();
        checkSale((String)p.get("status"),status,dep,mins,now.toInstant(ZoneOffset.UTC));
        var snap=new LinkedHashMap<>(p);
        snap.remove("status");
        snap.put("metric","ARRIVAL_DELAY_MINUTES_GTE");
        snap.put("scheduledDepartureUtc",dep.toString());
        snap.put("originTimeZone",flight.get("timeZone"));
        snap.put("combination","ONE_PAYOUT_PER_POLICY");
        snap.put("cancelRule","CANCELLED");
        snap.put("reviewRule","DIVERTED_OR_MISSING_ARRIVAL");
        var order=new HashMap<>(p);
        try { order.put("snapshot",json.writeValueAsString(snap)); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
        order.put("uid",uid); order.put("fid",fid); order.put("key",key); order.put("hash",digest);
        order.put("createdAt",now);
        var departure=LocalDateTime.ofInstant(dep,ZoneOffset.UTC);
        order.put("expiresAt",departure.plusHours((int)p.get("coverageHours")));
        if (dao.create(order)!=1) throw conflict("创建保单失败");
        long pid=((Number)order.get("policyId")).longValue();
        finance.collect(pid,uid,Long.parseLong(p.get("reserveId").toString()),
                new BigDecimal(p.get("premiumAmount").toString()),(String)p.get("currency"));
        if (dao.activate(pid,departure.minusMinutes(mins))!=1) throw conflict("未在截止前完成支付");
        return detail(uid,pid);
    }
}
