package com.flightdelayinsurance.module.analytics;

import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.module.system.Actor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import com.flightdelayinsurance.module.finance.ReconciliationMetrics;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

import static com.flightdelayinsurance.common.Inputs.forbidden;
import static com.flightdelayinsurance.common.Inputs.missing;

@RestController
@Profile("business")
@RequestMapping("/api/analytics")
public class AnalyticsController {
    private final AnalyticsQueries queries;

    private final JdbcTemplate db;
    private final ReconciliationMetrics reconciliation;

    public AnalyticsController(AnalyticsQueries queries,JdbcTemplate db,ReconciliationMetrics reconciliation) {
        this.reconciliation=reconciliation;
        this.queries = queries;
        this.db = db;
    }

    @GetMapping("/monitor")
    public ApiResponse<?> monitor(@RequestAttribute Actor actor) {
        actor.allow(Actor.ADMIN);
        var result=new java.util.LinkedHashMap<>(queries.monitoring());
        var primary=db.queryForMap("SELECT @@global.slow_query_log slowLog,@@global.long_query_time slowSeconds,@@global.read_only readOnly");
        if(db.getDataSource() instanceof com.zaxxer.hikari.HikariDataSource pool && pool.getHikariPoolMXBean()!=null) {
            var stats=pool.getHikariPoolMXBean();
            primary.put("active",stats.getActiveConnections());
            primary.put("idle",stats.getIdleConnections());
            primary.put("waiting",stats.getThreadsAwaitingConnection());
        }
        result.put("primary",primary);
        result.put("reconciliation",reconciliation.snapshot());
        return ApiResponse.success(result);
    }

    @GetMapping("/{report}")
    public ApiResponse<?> report(@RequestAttribute Actor actor, @PathVariable String report,
            @RequestParam Map<String, String> q) {
        String tool = AnalyticsQueries.tool(report);
        if (tool == null) throw missing("报表");
        if (!ReportSql.RISK.equals(tool)) actor.allow(Actor.ADMIN);
        var data = queries.execute(tool, q, true);
        data.put("items", data.remove("rows"));
        return ApiResponse.success(data);
    }

    public record Tool(@NotBlank String tool, @NotNull Map<String, String> parameters) {
    }

    public record Batch(@NotNull @Size(min = 1, max = 3) List<@Valid @NotNull Tool> calls) {
    }

    /** AI 侧负责自然语言和图表，本接口仅执行经授权的只读工具。 */
    @PostMapping("/agent/tools")
    public ApiResponse<?> tools(@RequestAttribute Actor actor, @RequestBody @Valid Batch request) {
        actor.allow(Actor.ADMIN);
        for (var op : request.calls()) {
            if (ReportSql.RISK.equals(op.tool())) throw forbidden();
            queries.plan(op.tool(), op.parameters());
        }
        return ApiResponse.success(request.calls().stream()
                .map(op -> queries.execute(op.tool(), op.parameters())).toList());
    }
}
