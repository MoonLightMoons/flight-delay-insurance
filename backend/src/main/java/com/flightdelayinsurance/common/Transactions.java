package com.flightdelayinsurance.common;

import com.flightdelayinsurance.common.exception.BusinessException;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.function.Supplier;

@Component
@Profile("business")
public class Transactions {
    private final TransactionTemplate unit;
    public Transactions(PlatformTransactionManager tm) {
        unit=new TransactionTemplate(tm);
        unit.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        unit.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        unit.setTimeout(8);
    }
    /** 事务结束后才可重试，绝不在同一已失败的事务里重放 SQL。 */
    public <T> T run(Supplier<T> operation) {
        for (int attempt=1;;attempt++) {
            try { return unit.execute(status -> operation.get()); }
            catch (PessimisticLockingFailureException ex) {
                if (attempt>=3) throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"锁等待超时，请稍后重试");
            }
        }
    }
}
