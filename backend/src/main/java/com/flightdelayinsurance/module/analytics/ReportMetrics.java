package com.flightdelayinsurance.module.analytics;

import java.util.*;

/** 最近 200 次实际分析读取，含连接排队和水位检查。不保留查询参数和用户信息。 */
final class ReportMetrics {
    private record Sample(String tool,long ms,boolean failed) {}
    private final Deque<Sample> samples=new ArrayDeque<>();
    synchronized void record(String tool,long ms,boolean failed) {
        if(samples.size()==200) samples.removeFirst();
        samples.addLast(new Sample(tool,ms,failed));
    }
    synchronized Map<String,Object> snapshot() {
        long[] times=samples.stream().mapToLong(Sample::ms).sorted().toArray();
        Map<String,Integer> slow=new HashMap<>();
        for(var s:samples) if(s.ms()>=1000) slow.merge(s.tool(),1,Integer::sum);
        return Map.of("count",times.length,"failed",samples.stream().filter(Sample::failed).count(),
                "p95Ms",times.length==0?0:times[(int)Math.ceil(times.length*.95)-1],
                "averageMs",Math.round(Arrays.stream(times).average().orElse(0)),
                "slow",slow.entrySet().stream().sorted(Map.Entry.<String,Integer>comparingByValue().reversed())
                        .map(e->Map.of("tool",e.getKey(),"count",e.getValue())).toList());
    }
}
