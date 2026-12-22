package com.flightdelayinsurance.module.analytics;

import com.flightdelayinsurance.common.exception.BusinessException;
import com.zaxxer.hikari.*;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.time.*;
import java.sql.*;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.stereotype.Component;
import org.slf4j.*;

/** 分析专用连接池不注册为主数据源。无从库配置时不向主库发送分析 SQL。 */
@Component
@Profile("business")
public class ReplicaReader {
    private final HikariDataSource pool;
    private final Semaphore consumers=new Semaphore(2,true);
    private static final Logger log=LoggerFactory.getLogger(ReplicaReader.class);
    public record Data(Instant asOf,List<Map<String,Object>> rows) {}

    public ReplicaReader(@Value("${analytics.url:}") String url,@Value("${analytics.username:}") String user,
                         @Value("${analytics.password:}") String password) {
        if (url.isBlank() || user.isBlank() || password.isBlank()) { pool=null; return; }
        var cfg=new HikariConfig();
        cfg.setJdbcUrl(url);cfg.setUsername(user);cfg.setPassword(password);
        cfg.setReadOnly(true);cfg.setPoolName("analytics-reader");
        cfg.setConnectionInitSql("SET time_zone='+00:00', SESSION max_execution_time=5000");
        cfg.setMaximumPoolSize(2);cfg.setMinimumIdle(0);
        cfg.setConnectionTimeout(2500);cfg.setInitializationFailTimeout(-1);
        cfg.addDataSourceProperty("connectTimeout",2000);
        cfg.addDataSourceProperty("socketTimeout",6000);
        pool=new HikariDataSource(cfg);
    }
    public boolean configured() { return pool!=null; }
    Map<String,Object> status(boolean rollup) {
        if(pool==null) return Map.of("online",false);
        var result=new LinkedHashMap<String,Object>();
        result.put("online",false);
        result.put("waiting",consumers.getQueueLength());
        try(var c=pool.getConnection();var s=c.createStatement()) {
            s.setQueryTimeout(2);
            try(var r=s.executeQuery("""
                    SELECT @@global.read_only,@@global.slow_query_log,@@global.long_query_time,
                           TIMESTAMPDIFF(SECOND,as_of,UTC_TIMESTAMP(3))
                    FROM v_analytics_watermark
                    """)) {
                if(r.next()) {
                    result.put("online",true);
                    result.put("readOnly",r.getBoolean(1));
                    result.put("slowLog",r.getBoolean(2));
                    result.put("slowSeconds",r.getDouble(3));
                    result.put("age",r.getLong(4));
                }
            }
            if(rollup) try(var r=s.executeQuery("""
                    SELECT (SELECT SUM(total) FROM v_analytics_rollup WHERE grain='C'),
                           (SELECT MAX(flight_date) FROM v_analytics_rollup WHERE grain='C'),
                           COUNT(*),MAX(settled_on) FROM v_analytics_settlement_product_daily
                    """)) {
                if(r.next()) {
                    result.put("flights",r.getLong(1));
                    result.put("lastFlight",r.getString(2));
                    result.put("dailyRows",r.getLong(3));
                    result.put("lastSettlement",r.getString(4));
                }
            }
        } catch(SQLException ex) {
            log.warn("从库监测不可用，SQLState={}",ex.getSQLState());
        }
        var stats=pool.getHikariPoolMXBean();
        if(stats!=null) {
            result.put("active",stats.getActiveConnections());
            result.put("idle",stats.getIdleConnections());
        }
        return result;
    }

    @PreDestroy public void shutdown() { if (pool!=null) pool.close(); }
    private BusinessException unavailable() {
        return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"分析从库未就绪或复制水位滞后，请稍后重试");
    }
    public Data execute(ReportSql.Plan plan) {
        if (pool==null) throw unavailable();
        try {
            if (!consumers.tryAcquire(2,java.util.concurrent.TimeUnit.SECONDS))
                throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS,"分析队列等待超过 2 秒，请稍后重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
        try (Connection connection=pool.getConnection()) {
            Instant watermark;
            try (var check=connection.createStatement()) {
                check.setQueryTimeout(5);
                try (var r=check.executeQuery("""
                    SELECT as_of FROM v_analytics_watermark WHERE @@global.read_only=1
                    AND TIMESTAMPDIFF(MICROSECOND,as_of,UTC_TIMESTAMP(3)) BETWEEN 0 AND 60000000
                    """)) {
                    if (!r.next()) throw unavailable();
                    watermark=r.getObject(1,LocalDateTime.class).toInstant(ZoneOffset.UTC);
                }
            }
            try (PreparedStatement sql=connection.prepareStatement(plan.sql())) {
                sql.setMaxRows(plan.limit()+1);
                sql.setQueryTimeout(5);
                for (int i=0;i<plan.params().size();i++) sql.setObject(i+1,plan.params().get(i));
                var rows=new ArrayList<Map<String,Object>>();
                var mapper=new ColumnMapRowMapper();
                try (ResultSet rs=sql.executeQuery()) {
                    while (rs.next()) rows.add(mapper.mapRow(rs,rows.size()));
                }
                return new Data(watermark,rows);
            }
        } catch (SQLException ex) {
            log.warn("分析从库 SQLState={} code={}",ex.getSQLState(),ex.getErrorCode());
            if (ex.getErrorCode()==1345 && plan.sql().startsWith("EXPLAIN "))
                throw new BusinessException(HttpStatus.FORBIDDEN,"从库账号无权查看该视图的执行计划");
            if (ex.getSQLState()!=null && ex.getSQLState().startsWith("42") && plan.sql().contains("(SELECT "))
                throw new BusinessException(HttpStatus.BAD_REQUEST,"字段、分组或函数不符合 MySQL 要求，请核对目录后修正");
            if (ex.getErrorCode()==1064 || ex.getErrorCode()==1270)
                throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR,"分析视图或模板异常");
            if (ex instanceof SQLTimeoutException || ex.getErrorCode()==3024 || ex.getErrorCode()==1317)
                throw new BusinessException(HttpStatus.GATEWAY_TIMEOUT,"分析超时，请缩短统计区间");
            throw unavailable();
        } finally { consumers.release(); }
    }
}
