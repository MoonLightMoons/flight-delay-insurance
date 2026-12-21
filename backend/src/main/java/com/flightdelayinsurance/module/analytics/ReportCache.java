package com.flightdelayinsurance.module.analytics;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** 仅供历史 BTS 聚合。按已校验的 SQL 计划区分参数和行数，进行中的同一查询只读一次。 */
final class ReportCache {
    private record Entry(long expiry,ReplicaReader.Data data) {}
    private final Map<ReportSql.Plan,Entry> entries=new LinkedHashMap<>(64,0.75f,true);
    private final Map<ReportSql.Plan,CompletableFuture<ReplicaReader.Data>> pending=new HashMap<>();
    private long hits;
    synchronized long hits() { return hits; }

    ReplicaReader.Data get(ReportSql.Plan plan,Supplier<ReplicaReader.Data> read) {
        CompletableFuture<ReplicaReader.Data> future;
        boolean owner;
        synchronized(this) {
            Entry e=entries.get(plan);
            if(e!=null && e.expiry()>System.nanoTime() && e.data().asOf().isAfter(Instant.now().minusSeconds(60))) {
                hits++;
                return e.data();
            }
            owner=!pending.containsKey(plan);
            future=pending.computeIfAbsent(plan,k->new CompletableFuture<>());
        }
        if(!owner) {
            try { return future.join(); }
            catch(CompletionException ex) {
                if(ex.getCause() instanceof RuntimeException cause) throw cause;
                throw ex;
            }
        }
        try {
            var data=read.get();
            synchronized(this) {
                entries.put(plan,new Entry(System.nanoTime()+TimeUnit.SECONDS.toNanos(20),data));
                if(entries.size()>64) entries.remove(entries.keySet().iterator().next());
            }
            future.complete(data);
            return data;
        } catch(RuntimeException | Error e) {
            future.completeExceptionally(e);
            throw e;
        } finally {
            synchronized(this) { pending.remove(plan); }
        }
    }
}
