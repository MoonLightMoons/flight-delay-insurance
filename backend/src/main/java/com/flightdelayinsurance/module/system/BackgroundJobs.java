package com.flightdelayinsurance.module.system;

import com.flightdelayinsurance.module.claim.ClaimDispatcher;
import com.flightdelayinsurance.module.analytics.ReplicaReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;

@Configuration
@Profile("business")
@EnableScheduling
public class BackgroundJobs {
    private final ClaimDispatcher dispatcher;
    private final JdbcTemplate db;
    private final boolean compensate;
    private final boolean heartbeat;
    private static final Logger log=LoggerFactory.getLogger(BackgroundJobs.class);
    public BackgroundJobs(ClaimDispatcher dispatcher,JdbcTemplate db,ReplicaReader reader,
                          @Value("${backend.compensate:false}") boolean compensate,
                          @Value("${backend.heartbeat:auto}") String heartbeatMode) {
        this.dispatcher=dispatcher;this.db=db;this.compensate=compensate;
        this.heartbeat=switch(heartbeatMode.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "auto" -> reader.configured();
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("BACKEND_HEARTBEAT 仅支持 auto、true 或 false");
        };
        log.info("分析复制水位心跳：{}（配置 {}）",heartbeat?"启用":"停用",heartbeatMode);
    }
    @Scheduled(fixedDelay=15000)
    public void refreshWatermark() {
        if (heartbeat && db.update("UPDATE analytics_watermark SET as_of=UTC_TIMESTAMP(3) WHERE id=1")!=1)
            log.warn("分析复制水位记录缺失，请核对 analytics.sql 部署");
    }
    @Scheduled(fixedDelay=30000)
    public void settle() {
        if (compensate) {
            db.update("""
                UPDATE insurance_policy SET status='EXPIRED'
                WHERE status='ACTIVE' AND expires_at<=UTC_TIMESTAMP(3)
                ORDER BY expires_at,policy_id LIMIT 200
                """);
            dispatcher.compensate();
        }
    }
}
