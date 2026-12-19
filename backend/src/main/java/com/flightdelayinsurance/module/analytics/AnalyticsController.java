package com.flightdelayinsurance.module.analytics;

import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.module.system.Actor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import java.math.*;
import org.slf4j.*;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import static com.flightdelayinsurance.common.Inputs.*;
import static com.flightdelayinsurance.module.analytics.ReportSql.*;

@RestController
@Profile("business")
@RequestMapping("/api/analytics")
public class AnalyticsController {
    private static final Logger audit=LoggerFactory.getLogger("analytics.audit");
    private static final Map<String,String> ROUTES=Map.of("on-time-rates",ON_TIME,"route-risk",RISK,
        "route-delay-rates",DELAY,"delay-causes",CAUSES,"severe-weather-routes",WEATHER,"settlement-ratios",CASH);
    private final ReplicaReader reader;
    public AnalyticsController(ReplicaReader reader) { this.reader=reader; }

    @GetMapping("/{report}")
    public ApiResponse<?> report(@RequestAttribute Actor actor,@PathVariable String report,@RequestParam Map<String,String> q) {
        String tool=ROUTES.get(report);
        if (tool==null) throw missing("报表");
        if (!RISK.equals(tool)) actor.allow(Actor.ADMIN);
        var data=execute(tool,q);
        data.put("items",data.remove("rows"));
        return ApiResponse.success(data);
    }
    public record Tool(@NotBlank String tool,@NotNull Map<String,String> parameters) {}
    public record Batch(@NotNull @Size(min=1,max=3) List<@Valid @NotNull Tool> calls) {}

    /** AI 侧负责自然语言和图表，本接口仅执行经授权的只读工具。 */
    @PostMapping("/agent/tools")
    public ApiResponse<?> tools(@RequestAttribute Actor actor,@RequestBody @Valid Batch request) {
        actor.allow(Actor.ADMIN);
        for (var op:request.calls()) {
            if (RISK.equals(op.tool())) throw forbidden();
            new ReportSql(op.parameters()).plan(op.tool());
        }
        return ApiResponse.success(request.calls().stream().map(op->execute(op.tool(),op.parameters())).toList());
    }

    private Map<String,Object> execute(String tool,Map<String,String> q) {
        Plan plan=new ReportSql(q).plan(tool);
        var id=UUID.randomUUID().toString();
        long start=System.nanoTime();
        var raw=reader.execute(plan);
        var result=new LinkedHashMap<String,Object>();
        var warnings=new LinkedHashSet<String>();
        List<Map<String,Object>> rows=raw.rows();
        if (CAUSES.equals(tool)) {
            rows=causes(rows.getFirst(),result);
            if (((Number)result.get("causeKnownFlights")).longValue()<30) warnings.add("完整归因样本少于 30 班");
        }
        boolean truncated=rows.size()>plan.limit();
        if (truncated) rows=rows.subList(0,plan.limit());
        for (var row:rows) {
            if (row.get("lowSample") instanceof Number n) row.put("lowSample",n.intValue()!=0);
            if (Boolean.TRUE.equals(row.get("lowSample"))) warnings.add("有效样本少于 30 班");
            if (row.get("weatherUnknownFlights") instanceof Number n && n.longValue()>0) warnings.add("部分延误班次缺少天气归因");
        }
        if (rows.isEmpty()) warnings.add("该范围没有匹配记录");
        if (truncated) warnings.add("按返回上限截取");
        result.put("queryId",id);result.put("tool",tool);result.put("parameters",q);
        result.put("dataSource",CASH.equals(tool)?"SIMULATED":"BTS");
        result.put("metricVersion","v1");result.put("dataAsOf",raw.asOf());
        result.put("rowCount",rows.size());result.put("truncated",truncated);
        result.put("rows",rows);result.put("warnings",warnings);
        result.put("columns",rows.isEmpty()?List.of():columns(rows));
        audit.info("分析请求 {} {} 区间 {} 到 {} 从库 {} 行 {} ms",id,tool,q.get("dateFrom"),
            q.get("dateTo"),rows.size(),(System.nanoTime()-start)/1000000);
        return result;
    }
    private static BigDecimal ratio(long x,long y) {
        return y==0?null:BigDecimal.valueOf(x).divide(BigDecimal.valueOf(y),4,RoundingMode.HALF_UP);
    }
    static List<Map<String,Object>> causes(Map<String,Object> row,Map<String,Object> result) {
        long total=CAUSE_TYPES.stream().mapToLong(key->((Number)row.get(key)).longValue()).sum();
        long delayed=((Number)row.get("delayedFlights")).longValue(),known=((Number)row.get("causeKnownFlights")).longValue();
        result.put("delayedFlights",delayed);result.put("causeKnownFlights",known);
        result.put("causeCoverageRate",ratio(known,delayed));result.put("totalCauseMinutes",total);
        var data=new ArrayList<Map<String,Object>>();
        for (String type:CAUSE_TYPES) {
            var item=new LinkedHashMap<String,Object>();
            long n=((Number)row.get(type)).longValue();
            item.put("causeType",type);item.put("causeMinutes",n);item.put("causeShare",ratio(n,total));
            data.add(item);
        }
        return data;
    }
    private List<Map<String,String>> columns(List<Map<String,Object>> rows) {
        var labels=Map.ofEntries(Map.entry("route","航线"),Map.entry("totalFlights","航班总数"),
            Map.entry("eligibleFlights","有效样本"),Map.entry("delayRate","到达延误率"),
            Map.entry("onTimeRate","准点率"),Map.entry("cancellationRate","取消率"),
            Map.entry("averageArrivalDelayMinutes","平均晚到分钟数"),Map.entry("premiumAmount","保费"),
            Map.entry("payoutAmount","赔款"),Map.entry("cashPayoutRatio","现金赔付比"),
            Map.entry("causeMinutes","归因时长"),Map.entry("causeShare","归因占比"),
            Map.entry("severeWeatherDelayRate","严重天气延误占比"));
        return rows.getFirst().keySet().stream().map(key->{
            String unit=key.endsWith("Minutes")?"分钟":key.endsWith("Amount")?"元":key.endsWith("Flights")?"班":
                key.endsWith("Rate") || key.endsWith("Ratio") || key.endsWith("Share")?"比例":"";
            String type=key.equals("lowSample")?"boolean":key.endsWith("Amount")?"decimalString":
                !unit.isEmpty() || key.endsWith("Count")?"number":"string";
            return Map.of("key",key,"label",labels.getOrDefault(key,key),"type",type,"unit",unit);
        }).toList();
    }
}
