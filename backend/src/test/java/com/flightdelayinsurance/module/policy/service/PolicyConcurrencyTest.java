package com.flightdelayinsurance.module.policy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.flightdelayinsurance.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class PolicyConcurrencyTest {
    private static class ControlledService extends PolicyService {
        final AtomicInteger attempts=new AtomicInteger();
        final CountDownLatch entered=new CountDownLatch(1);
        final CountDownLatch release=new CountDownLatch(1);
        boolean failFirst;

        ControlledService() {
            super(null,null,new ObjectMapper(),mock(PlatformTransactionManager.class));
        }
        @Override Map<String,Object> issueTransaction(long uid,long fid,long product,String key) {
            int id=attempts.incrementAndGet();
            if(id==1) {
                entered.countDown();
                try { assertTrue(release.await(5,TimeUnit.SECONDS)); }
                catch(InterruptedException e) { throw new AssertionError(e); }
                if(failFirst) throw PolicyRule.conflict("余额不足");
            }
            return Map.of("policyId",id,"termsSnapshot",new ObjectMapper().createObjectNode());
        }
        Map<String,Object> run() { return issue(1,2,3,"a"); }
    }

    private Thread waiting(ControlledService service,FutureTask<Map<String,Object>> task) throws Exception {
        assertTrue(service.entered.await(2,TimeUnit.SECONDS));
        Thread thread=Thread.ofPlatform().start(task);
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(thread.getState()!=Thread.State.TIMED_WAITING && System.nanoTime()<deadline)
            Thread.sleep(1);
        assertEquals(Thread.State.TIMED_WAITING,thread.getState());
        return thread;
    }

    @Test void sharesOnlyIdenticalInflightRequests() throws Exception {
        var service=new ControlledService();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var first=executor.submit(service::run);
            var other=new FutureTask<>(service::run);
            waiting(service,other);
            try {
                service.issue(4,2,3,"a");
                service.issue(1,4,3,"a");
                service.issue(1,2,4,"a");
                service.issue(1,2,3,"b");
                assertEquals(5,service.attempts.get());
            } finally { service.release.countDown(); }
            var original=first.get();
            assertEquals(original,other.get());
            ((ObjectNode)other.get().get("termsSnapshot")).put("x",true);
            assertNotEquals(original,other.get());
            assertEquals(6,service.run().get("policyId"));
        }
    }

    @Test void rollbackIsPropagatedAndCanRetry() throws Exception {
        var service=new ControlledService();
        service.failFirst=true;
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var first=executor.submit(service::run);
            var other=new FutureTask<>(service::run);
            waiting(service,other);
            service.release.countDown();
            for(var result:List.of(first,other)) {
                var cause=assertThrows(ExecutionException.class,result::get).getCause();
                assertEquals(HttpStatus.CONFLICT,assertInstanceOf(BusinessException.class,cause).getStatus());
            }
            assertEquals(2,service.run().get("policyId"));
        }
    }

    @Test void interruptedWaitDoesNotCancelOwner() throws Exception {
        var service=new ControlledService();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var first=executor.submit(service::run);
            var other=new FutureTask<>(service::run);
            waiting(service,other).interrupt();
            try {
                var cause=assertThrows(ExecutionException.class,other::get).getCause();
                assertEquals(HttpStatus.SERVICE_UNAVAILABLE,assertInstanceOf(BusinessException.class,cause).getStatus());
            } finally { service.release.countDown(); }
            assertEquals(1,first.get().get("policyId"));
        }
    }
}
