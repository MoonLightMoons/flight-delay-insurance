package com.flightdelayinsurance.module.analytics;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReportCacheTest {
    private final ReportCache cache=new ReportCache();
    private final ReportSql.Plan plan=new ReportSql.Plan("SELECT ?",List.of(1),1);

    @Test void failureAndOldWatermarkDoNotPoisonCache() {
        assertThrows(IllegalArgumentException.class,()->cache.get(plan,()->{throw new IllegalArgumentException();}));
        cache.get(plan,()->new ReplicaReader.Data(Instant.now().minusSeconds(61),List.of()));
        var fresh=new ReplicaReader.Data(Instant.now(),List.of());
        assertSame(fresh,cache.get(plan,()->fresh));
        assertSame(fresh,cache.get(plan,()->fail("重复读取")));
        var other=new ReportSql.Plan("SELECT ?",List.of(2),1);
        assertNotSame(fresh,cache.get(other,()->new ReplicaReader.Data(Instant.now(),List.of())));
        assertEquals(1,cache.hits());
    }

    @Test void concurrentReadsShareOneResult() throws Exception {
        var reads=new AtomicInteger();
        var barrier=new CyclicBarrier(5);
        try(var pool=Executors.newFixedThreadPool(5)) {
            Callable<ReplicaReader.Data> task=()->{
                barrier.await(3,TimeUnit.SECONDS);
                return cache.get(plan,()->{
                    reads.incrementAndGet();
                    return new ReplicaReader.Data(Instant.now(),List.of());
                });
            };
            var results=pool.invokeAll(java.util.Collections.nCopies(5,task),5,TimeUnit.SECONDS);
            for(var r:results) assertSame(results.getFirst().get(),r.get());
            assertEquals(1,reads.get());
        }
    }

    @Test void metricsKeepOnlyLastTwoHundred() {
        var metrics=new ReportMetrics();
        metrics.record("old",3000,true);
        for(int i=1;i<=200;i++) metrics.record("new",i*5,i==200);
        var result=metrics.snapshot();
        assertEquals(200,result.get("count"));
        assertEquals(950L,result.get("p95Ms"));
        assertEquals(1L,result.get("failed"));
        assertEquals(List.of(java.util.Map.of("tool","new","count",1)),result.get("slow"));
    }
}
