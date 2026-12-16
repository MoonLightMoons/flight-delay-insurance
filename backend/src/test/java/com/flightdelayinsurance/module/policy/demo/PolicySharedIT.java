package com.flightdelayinsurance.module.policy.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.service.PolicyService;
import com.flightdelayinsurance.module.policy.service.PremiumPort;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 仅由 shared_check.py 显式启动。使用真实事务和 Mapper，航班表只读，资金为专用测试数据。 */
@SpringBootTest(properties = {"spring.sql.init.mode=never", "spring.jackson.deserialization.fail-on-unknown-properties=true"})
@ActiveProfiles("policy-demo")
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named="POLICY_SMOKE_DB", matches="[A-Za-z0-9_-]+")
class PolicySharedIT {
    @Autowired MockMvc mvc;
    @Autowired PolicyService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired AtomicBoolean failAfterPayment;

    @TestConfiguration(proxyBeanMethods=false)
    static class TestBeans {
        @Bean(destroyMethod="close")
        TestTables dataSource(DataSourceProperties properties) {
            var url = properties.getUrl();
            var name = System.getenv("POLICY_SMOKE_DB");
            if (name == null || !name.matches("[A-Za-z0-9_-]+") || !url.contains("/"+name+"?")
                    || !url.matches(".*[?&]sslMode=VERIFY_IDENTITY(&.*)?"))
                throw new IllegalArgumentException("请核对小样本复测目标和 TLS 配置");
            var pool = properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
            pool.setMaximumPoolSize(4);
            pool.setMinimumIdle(1);
            pool.setReadOnly(!Set.of("issue","replay").contains(System.getenv().getOrDefault("POLICY_SMOKE_MODE","")));
            return new TestTables(pool);
        }

        @Bean AtomicBoolean failAfterPayment() { return new AtomicBoolean(false); }

        @Bean @Primary
        PremiumPort testPayment(DemoFinance delegate, AtomicBoolean failAfterPayment) {
            return (pid, uid, reserve, amount, currency) -> {
                delegate.collect(pid, uid, reserve, amount, currency);
                if (failAfterPayment.getAndSet(false))
                    throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR,"S1-03 流水写入后模拟中断");
            };
        }
    }

    // 仅在测试数据源中改写六个固定标识符。参数仍由原始 PreparedStatement 绑定。
    static final class TestTables extends DelegatingDataSource implements AutoCloseable {
        private final HikariDataSource pool;
        private static final Pattern NAMES=Pattern.compile(
            "\\b(passenger|insurance_product|insurance_policy|passenger_wallet|insurance_reserve|fund_transaction)\\b");
        TestTables(HikariDataSource pool) { super(pool); this.pool=pool; }
        @Override public void close() { pool.close(); }

        static String scoped(String sql) throws SQLException {
            String statement=NAMES.matcher(sql.strip()).replaceAll("s103_test_$1");
            if (statement.contains(";") || !(statement.startsWith("SELECT ") ||
                    statement.startsWith("INSERT INTO s103_test_insurance_policy(") ||
                    statement.startsWith("INSERT INTO s103_test_fund_transaction(") ||
                    statement.startsWith("UPDATE s103_test_insurance_policy SET ") ||
                    statement.startsWith("UPDATE s103_test_insurance_reserve SET ") ||
                    statement.startsWith("UPDATE s103_test_passenger_wallet SET ")))
                throw new SQLException("复测只允许已登记的查询和投保写入");
            return statement;
        }

        @Override public Connection getConnection(String user,String password) throws SQLException {
            throw new SQLException("禁止切换测试账号");
        }
        @Override public Connection getConnection() throws SQLException {
            Connection connection=pool.getConnection();
            return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},
                (proxy,method,args)->{
                    switch (method.getName()) {
                        case "prepareStatement" -> args[0]=scoped((String)args[0]);
                        case "createStatement","prepareCall" -> throw new SQLException("仅允许预编译语句");
                    }
                    try { return method.invoke(connection,args); }
                    catch (InvocationTargetException e) { throw e.getCause(); }
                });
        }
    }

    private String balances() {
        return jdbc.queryForObject("""
            SELECT CONCAT_WS('/',(SELECT COUNT(*) FROM insurance_policy),
              (SELECT COUNT(*) FROM fund_transaction),
              (SELECT balance_amount FROM passenger_wallet WHERE passenger_id=?),
              (SELECT balance_amount FROM passenger_wallet WHERE passenger_id=2),
              (SELECT balance_amount FROM insurance_reserve WHERE reserve_id=1))
            """,String.class,1);
    }

    private JsonNode purchase(long flight, String key, int expected) throws Exception {
        String body=json.writeValueAsString(Map.of("flightId",String.valueOf(flight),"productId","2"));
        return json.readTree(mvc.perform(post("/api/policies").header("Idempotency-Key",key)
                .contentType("application/json").content(body)).andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsByteArray());
    }

    private JsonNode ask(String policy, String question) throws Exception {
        String body=json.writeValueAsString(Map.of("policyId",policy,"question",question));
        return json.readTree(mvc.perform(post("/api/policy-questions").contentType("application/json").content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
    }

    private String storedKey(long flight) {
        String key=jdbc.queryForObject("""
            SELECT request_id FROM insurance_policy
            WHERE passenger_id=1 AND product_id=2 AND status='ACTIVE' AND flight_id=?
            """,String.class,flight);
        assertNotNull(key);
        return key;
    }

    private static String nextKey() { return UUID.randomUUID().toString(); }

    @Test void readOnlyProbe() {
        assertEquals(System.getenv("POLICY_SMOKE_DB"),jdbc.queryForObject("SELECT DATABASE() WHERE ?=1",String.class,1));
        assertEquals(2,jdbc.queryForObject("""
            SELECT COUNT(*) FROM flight_identity i JOIN flight_schedule s
              ON i.flight_date=s.flight_date AND i.flight_id=s.flight_id AND i.data_source=s.data_source
            WHERE i.flight_id IN (?,?) AND i.data_source='SIMULATED' AND s.status='SCHEDULED'
            """,Integer.class,Long.valueOf(System.getenv("POLICY_SMOKE_FIRST")),Long.valueOf(System.getenv("POLICY_SMOKE_SECOND"))));
    }

    @Test
    @EnabledIfEnvironmentVariable(named="POLICY_SMOKE_MODE",matches="issue|replay")
    void smallRemoteRun() throws Exception {
        var report = new LinkedHashMap<String,Object>();
        var checks = new LinkedHashMap<String,Object>();
        var out=Path.of(System.getenv("POLICY_SMOKE_FILE"));
        assertFalse(Files.exists(out));
        assertEquals(System.getenv("POLICY_SMOKE_DB"),jdbc.queryForObject("SELECT DATABASE() WHERE ?=1",String.class,1));
        assertEquals(6,jdbc.queryForObject("""
            SELECT COUNT(*) FROM information_schema.tables
            WHERE table_schema=DATABASE() AND LEFT(table_name,10)='s103_test_' AND table_comment=?
            """,Integer.class,"S1-03_SMALL_CHECK"));
        assertEquals(2,jdbc.queryForObject("""
            SELECT COUNT(*) FROM passenger WHERE (passenger_id=1 AND account_ref=?)
            OR (passenger_id=2 AND account_ref='S1-03-check-02')
            """,Integer.class,"S1-03-check-01"));
        assertEquals("STD/1.0/20.00",jdbc.queryForObject(
                "SELECT CONCAT_WS('/', product_code, terms_version, premium_amount) FROM insurance_product WHERE product_id=?",
                String.class,2));
        long first=Long.parseLong(System.getenv("POLICY_SMOKE_FIRST"));
        long second=Long.parseLong(System.getenv("POLICY_SMOKE_SECOND"));
        assertNotEquals(first,second);
        report.put("flightIds",List.of(first,second));
        report.put("balanceFields",List.of("policyCount","premiumCount","wallet1","wallet2","reserve"));
        boolean replay="replay".equals(System.getenv("POLICY_SMOKE_MODE"));
        report.put("mode",replay?"replay":"issue");
        String initial=balances();
        assertEquals(replay?"2/2/460.00/0.00/100040.00":"0/0/500.00/0.00/100000.00",initial);
        String firstKey=replay?storedKey(first):nextKey();
        String secondKey=replay?storedKey(second):nextKey();
        report.put("initial",initial);

        var insufficient=assertThrows(BusinessException.class,()->service.issue(2,first,2,nextKey()));
        assertEquals(HttpStatus.CONFLICT,insufficient.getStatus());
        assertTrue(insufficient.getMessage().contains("余额不足"));
        assertEquals(initial,balances());
        checks.put("insufficient",Map.of("message",insufficient.getMessage(),"after",balances()));

        if (!replay) {
            failAfterPayment.set(true);
            var failure=purchase(first,nextKey(),500);
            assertFalse(failAfterPayment.get());
            assertEquals("S1-03 流水写入后模拟中断",failure.path("message").asText());
            assertEquals(initial,balances());
            checks.put("rollback",Map.of("code",500,"message",failure.path("message"),"after",balances()));
        }
        var issue=purchase(first,firstKey,200).path("data");
        String policy=issue.path("policyId").asText();
        assertEquals("ACTIVE",issue.path("status").asText());
        assertEquals(String.valueOf(first),issue.path("flightId").asText());
        assertEquals("20.00",issue.path("premiumAmount").asText());
        String paid=balances();
        assertEquals(replay?initial:"1/1/480.00/0.00/100020.00",paid);
        checks.put(replay?"replayed":"issued",Map.of("id",policy,"status",issue.path("status"),"after",paid));

        var duplicate=purchase(first,nextKey(),409);
        assertTrue(duplicate.path("message").asText().contains("已投保"));
        assertEquals(paid,balances());
        checks.put("duplicate",Map.of("code",409,"message",duplicate.path("message"),"after",balances()));

        var start=new CyclicBarrier(3);
        var results=new ArrayList<String>();
        try (var pool=Executors.newFixedThreadPool(3)) {
            Callable<String> submit=()->{
                start.await(15,TimeUnit.SECONDS);
                var data=purchase(second,secondKey,200).path("data");
                assertEquals("ACTIVE",data.path("status").asText());
                assertEquals(String.valueOf(second),data.path("flightId").asText());
                return data.path("policyId").asText();
            };
            var tasks=pool.invokeAll(List.of(submit,submit,submit),35,TimeUnit.SECONDS);
            for (var task:tasks) results.add(task.get());
        }
        assertEquals(1,Set.copyOf(results).size());
        assertFalse(results.getFirst().isBlank());
        assertNotEquals(policy,results.getFirst());
        String end=balances();
        assertEquals("2/2/460.00/0.00/100040.00",end);
        assertEquals(2,jdbc.queryForObject("""
            SELECT COUNT(*) FROM insurance_policy p JOIN fund_transaction f ON f.policy_id=p.policy_id
            WHERE p.status='ACTIVE' AND f.amount=p.premium_amount AND f.business_type='PREMIUM'
            AND f.reserve_id=p.reserve_id AND CAST(f.currency AS BINARY)=CAST(p.currency AS BINARY)
              AND p.passenger_id=?
            """,Integer.class,1));
        checks.put("concurrentReplay",Map.of("returnedPolicyIds",results,"after",end,"reconciled",2));

        var detail=json.readTree(mvc.perform(get("/api/policies/"+policy)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data");
        JsonNode snapshot=detail.path("termsSnapshot");
        assertEquals(issue.path("termsSnapshot"),snapshot);
        assertEquals("STD",snapshot.path("productCode").asText());
        assertEquals("1.0",snapshot.path("termsVersion").asText());
        assertEquals(120,snapshot.path("delayThresholdMinutes").asInt());
        assertEquals("200.00",snapshot.path("payoutAmount").asText());
        checks.put("snapshot",snapshot);

        var answers=new LinkedHashMap<String,JsonNode>();
        for (String q:List.of("到达延误119分钟赔吗","到达延误120分钟赔吗","我的保单这班能赔吗",
                             "取消和延误能叠加吗","我的保单怎么做红烧肉")) {
            var response=ask(policy,q);
            if (q.startsWith("到达")) {
                boolean pay=q.contains("120");
                assertEquals("CITED_EXTRACT",response.path("mode").asText());
                assertEquals(pay?"PAY":"NO_PAY",response.at("/trial/direction").asText());
                assertEquals(pay?"200.00":"0.00",response.at("/trial/payoutAmount").asText());
                assertEquals("STD-1.0-3",response.at("/citations/0/id").asText());
            } else if (q.contains("这班")) {
                assertTrue(response.path("context").asText().contains("计划状态"));
                assertEquals("STD-1.0-3",response.at("/citations/0/id").asText());
                assertFalse(response.has("trial"));
            } else if (q.contains("取消")) {
                assertEquals("STD-1.0-4",response.at("/citations/0/id").asText());
                assertEquals("STD-1.0-3",response.at("/citations/1/id").asText());
            } else {
                assertEquals("NO_EVIDENCE",response.path("mode").asText());
                assertTrue(response.path("citations").isEmpty());
            }
            answers.put(q,response);
        }
        assertEquals(end,balances());
        checks.put("policyRag",answers);
        report.put("checks",checks);
        report.put("verifiedAtUtc",java.time.Instant.now().toString());
        Files.writeString(out,json.writerWithDefaultPrettyPrinter().writeValueAsString(report)+"\n",StandardOpenOption.CREATE_NEW);
    }
}
