package com.flightdelayinsurance.module.system;

import com.flightdelayinsurance.module.claim.ClaimDispatcher;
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
    @Value("${backend.compensate:false}") boolean compensate;
    @Value("${backend.heartbeat:false}") boolean heartbeat;
    public BackgroundJobs(ClaimDispatcher dispatcher,JdbcTemplate db) { this.dispatcher=dispatcher;this.db=db; }
    @Scheduled(fixedDelay=15000)
    public void refreshWatermark() {
        if (heartbeat) db.update("UPDATE analytics_watermark SET as_of=UTC_TIMESTAMP(3) WHERE id=1");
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
