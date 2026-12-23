package com.flightdelayinsurance.module.finance;

import com.flightdelayinsurance.module.finance.CheckpointService.Target;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("business")
@ConditionalOnProperty(name="backend.checkpoints",havingValue="true",matchIfMissing=true)
public class CheckpointJob {
    private static final Logger log=LoggerFactory.getLogger(CheckpointJob.class);
    private final CheckpointService service;
    public CheckpointJob(CheckpointService service) { this.service=service; }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(cron="0 0 0 * * *",zone="UTC")
    public void collect() {
        try {
            for (Long id:service.reserves()) capture(new Target(null,id.toString()));
            for (Long id:service.pendingWallets()) capture(new Target(id.toString(),null));
        } catch (RuntimeException e) {
            log.error("余额快照候选查询失败，检查主库连接和权限，{}",e.getClass().getSimpleName());
        }
    }

    private void capture(Target target) {
        try {
            service.capture(target,true);
        } catch (RuntimeException e) {
            log.error("余额快照失败 {}={}，{}",target.column(),target.key(),e.getClass().getSimpleName());
        }
    }
}
