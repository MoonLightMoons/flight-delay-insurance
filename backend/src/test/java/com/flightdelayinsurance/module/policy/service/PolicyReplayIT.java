package com.flightdelayinsurance.module.policy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flightdelayinsurance.module.policy.mapper.PolicyMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import static org.junit.jupiter.api.Assertions.*;

/** 仅回放已提交的演示保单。保留真实事务和行锁，在执行器入口拒绝任何 DML。 */
@EnabledIfEnvironmentVariable(named="FDI_REPLAY_CONFIRM",matches="existing-demo-only")
class PolicyReplayIT {
    @Intercepts({
        @Signature(type=Executor.class,method="update",args={MappedStatement.class,Object.class}),
        @Signature(type=Executor.class,method="query",args={MappedStatement.class,Object.class,RowBounds.class,ResultHandler.class})
    })
    public static class Probe implements Interceptor {
        final LongAdder locks=new LongAdder(),lockTime=new LongAdder(),reads=new LongAdder();
        public Object intercept(Invocation call) throws Throwable {
            if (!call.getMethod().getName().equals("query")) throw new AssertionError("禁止修改数据");
            String id=((MappedStatement)call.getArgs()[0]).getId();
            String name=id.substring(id.lastIndexOf('.')+1);
            if (!Set.of("lockPassenger","previous","detail").contains(name))
                throw new AssertionError("命中非重放路径");
            reads.increment();
            if (!name.equals("lockPassenger")) return call.proceed();
            locks.increment();
            long start=System.nanoTime();
            try { return call.proceed(); }
            finally { lockTime.add(System.nanoTime()-start); }
        }
    }

    private record Order(long pid,long fid,long product,String key) {}
    private record Sample(long elapsed,long end,boolean ok) {}
    private final Probe probe=new Probe();
    private PolicyService service;
    private JdbcTemplate db;
    private List<Order> orders;
    private List<Map<String,Object>> initial;

    private List<Map<String,Object>> snapshot() {
        return db.queryForList("""
            SELECT p.policy_id,p.flight_id,p.status,p.premium_amount,w.balance_amount wallet,
                   r.balance_amount reserve,t.transaction_id,t.business_type,t.amount
            FROM insurance_policy p JOIN passenger_wallet w ON w.passenger_id=p.passenger_id
            JOIN insurance_reserve r ON r.reserve_id=p.reserve_id
            LEFT JOIN fund_transaction t ON t.policy_id=p.policy_id
            WHERE p.passenger_id=1 ORDER BY p.policy_id,t.transaction_id
            """);
    }

    @Test void compare() throws Exception {
        Properties p=new Properties();
        try(var in=Files.newBufferedReader(Path.of("../.env"))) { p.load(in); }
        var cfg=new HikariConfig();
        cfg.setJdbcUrl(p.getProperty("DB_URL"));
        cfg.setUsername(p.getProperty("DB_USERNAME"));
        cfg.setPassword(p.getProperty("DB_PASSWORD"));
        cfg.setMaximumPoolSize(4);
        cfg.setConnectionTimeout(4000);
        cfg.setConnectionInitSql("SET SESSION innodb_lock_wait_timeout=3, time_zone='+00:00'");
        try(var pool=new HikariDataSource(cfg);var workers=Executors.newFixedThreadPool(64)) {
            db=new JdbcTemplate(pool);
            assertEquals("flight_delay_insurance",db.queryForObject("SELECT DATABASE()",String.class));
            orders=db.query("""
                SELECT p.policy_id,p.flight_id,p.product_id,p.request_id
                FROM insurance_policy p JOIN flight_identity f ON f.flight_id=p.flight_id
                WHERE p.passenger_id=1 AND p.policy_id IN (1,2) AND f.data_source='SIMULATED'
                AND p.request_hash=SHA2(CONCAT(p.flight_id,'|',p.product_id),256)
                AND (SELECT COUNT(*) FROM fund_transaction t WHERE t.policy_id=p.policy_id
                     AND t.business_type='PREMIUM' AND t.amount=p.premium_amount)=1
                ORDER BY p.policy_id
                """,(rs,i)->new Order(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getString(4)));
            assertEquals(2,orders.size(),"缺少已签发的两张演示保单");
            initial=snapshot();
            var factory=new SqlSessionFactoryBean();
            factory.setDataSource(pool);
            factory.setPlugins(probe);
            var sessions=Objects.requireNonNull(factory.getObject());
            sessions.getConfiguration().addMapper(PolicyMapper.class);
            var dao=new SqlSessionTemplate(sessions).getMapper(PolicyMapper.class);
            service=new PolicyService(dao,(a,b,c,d,e)->fail("禁止扣款"),new ObjectMapper(),
                    new DataSourceTransactionManager(pool));
            batch(workers,4,2,false,0);
            batch(workers,4,2,true,0);
            for (int n:new int[]{32,64}) {
                for (int round=1;round<=3;round++) {
                    int keys=n==32?1:2;
                    batch(workers,n,keys,round%2==0,round);
                    batch(workers,n,keys,round%2!=0,round);
                }
            }
        }
    }

    private void batch(ExecutorService pool,int n,int keys,boolean merge,int round) throws Exception {
        var ready=new CountDownLatch(n);
        var go=new CountDownLatch(1);
        var jobs=new ArrayList<Future<Sample>>();
        probe.locks.reset(); probe.reads.reset(); probe.lockTime.reset();
        for (int i=0;i<n;i++) {
            var o=orders.get(i%keys);
            jobs.add(pool.submit(()->{
                ready.countDown();
                if(!go.await(10,TimeUnit.SECONDS)) throw new TimeoutException();
                long start=System.nanoTime();
                boolean ok;
                try {
                    var data=merge?service.issue(1,o.fid,o.product,o.key)
                                  :service.issueTransaction(1,o.fid,o.product,o.key);
                    ok=Long.toString(o.pid).equals(data.get("policyId")) &&
                       Long.toString(o.fid).equals(data.get("flightId")) && "1".equals(data.get("passengerId"));
                } catch(RuntimeException e) {
                    System.out.println("REPLAY_ERROR "+e.getClass().getSimpleName());
                    ok=false;
                }
                long end=System.nanoTime();
                return new Sample(end-start,end,ok);
            }));
        }
        assertTrue(ready.await(10,TimeUnit.SECONDS));
        long start=System.nanoTime();
        go.countDown();
        long[] times=new long[n];
        int ok=0;
        long end=start;
        for(int i=0;i<n;i++) {
            var sample=jobs.get(i).get(20,TimeUnit.SECONDS);
            if(sample.ok) ok++;
            times[i]=sample.elapsed;
            end=Math.max(end,sample.end);
        }
        Arrays.sort(times);
        assertTrue(initial.equals(snapshot()),"保单、流水或余额发生变化，停止测试");
        System.out.printf(Locale.ROOT,"REPLAY %d,%d,%d,%s,%d,%d,%d,%.2f,%.2f,%.2f,%.2f,%.2f%n",
            round,n,keys,merge?"merged":"baseline",ok,probe.locks.sum(),probe.reads.sum(),
            probe.lockTime.sum()/1e6,times[n/2-1]/1e6,times[(int)Math.ceil(n*.95)-1]/1e6,
            (end-start)/1e6,ok*1e9/(end-start));
        assertEquals(n,ok);
        assertEquals(3*probe.locks.sum(),probe.reads.sum());
        if(!merge) assertEquals(n,probe.locks.sum());
        else if(round>0) assertTrue(probe.locks.sum()<n);
        Thread.sleep(250);
    }
}
