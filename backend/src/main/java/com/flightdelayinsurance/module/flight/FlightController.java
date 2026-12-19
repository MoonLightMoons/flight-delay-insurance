package com.flightdelayinsurance.module.flight;

import java.time.LocalDate;
import java.util.*;
import jakarta.validation.Valid;
import com.flightdelayinsurance.common.Page;
import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.module.claim.ClaimDispatcher;
import com.flightdelayinsurance.module.system.Actor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import static com.flightdelayinsurance.common.Inputs.*;
import static com.flightdelayinsurance.common.api.ApiResponse.success;

@RestController
@Profile("business")
@RequestMapping("/api")
public class FlightController {
    private final FlightQuery query;
    private final FlightOperations operations;
    private final JdbcTemplate db;
    private final ClaimDispatcher dispatch;
    public FlightController(FlightQuery query,FlightOperations ops,JdbcTemplate db,ClaimDispatcher dispatch) {
        this.query=query; this.operations=ops; this.db=db; this.dispatch=dispatch;
    }
    @GetMapping("/flights")
    public ApiResponse<?> list(@RequestParam Map<String,String> filters,@RequestParam LocalDate dateFrom,
                               @RequestParam LocalDate dateTo,Page page) {
        return success(query.list(filters,dateFrom,dateTo,page));
    }
    @GetMapping("/flights/{flightId}")
    public ApiResponse<?> detail(@PathVariable String flightId) { return success(query.detail(id(flightId))); }
    @PostMapping("/flights")
    public ApiResponse<?> create(@RequestAttribute Actor actor,@RequestBody @Valid FlightOperations.Plan p) {
        return success(query.detail(operations.create(p,actor)));
    }
    @PatchMapping("/flights/{flightId}/operations")
    public ApiResponse<?> operate(@RequestAttribute Actor actor,@PathVariable String flightId,
                                  @RequestBody @Valid FlightOperations.Change input) {
        var event=operations.change(id(flightId),input,actor);
        // 运控已提交，后续每张保单单独核定、付款。可用日志编号补偿。
        var result=new LinkedHashMap<String,Object>();
        result.put("event",event);
        if (FlightRules.TERMINAL.contains(event.status())) result.put("claims",dispatch.afterCommit(id(event.eventId())));
        return success(result);
    }
    @GetMapping("/flights/{flightId}/operations")
    public ApiResponse<?> log(@RequestAttribute Actor actor,@PathVariable String flightId,Page page) {
        actor.allow(Actor.OPS,Actor.ADMIN);
        return success(page.query(db,"""
            CAST(event_id AS CHAR) eventId,CAST(flight_id AS CHAR) flightId,version,previous_status previousStatus,
            status,operator_ref operatorRef,change_detail changeDetail,DATE_FORMAT(occurred_at,'%Y-%m-%dT%H:%i:%s.%fZ') occurredAt
            ""","FROM flight_operation_log WHERE flight_id=?","version DESC",id(flightId)));
    }
    @GetMapping("/airports")
    public ApiResponse<?> airports(Page page) {
        return success(page.query(db,"CAST(airport_id AS CHAR) airportId,airport_code airportCode,airport_name airportName,time_zone timeZone",
                "FROM airport","airport_id"));
    }
    @GetMapping("/carriers")
    public ApiResponse<?> carriers(Page page) {
        return success(page.query(db,"CAST(carrier_id AS CHAR) carrierId,bts_carrier_code carrierCode,carrier_name carrierName",
                "FROM carrier","carrier_id"));
    }
    @GetMapping("/aircraft")
    public ApiResponse<?> aircraft(Page page) {
        return success(page.query(db,"CAST(aircraft_id AS CHAR) aircraftId,tail_number tailNumber,aircraft_type aircraftType",
                "FROM aircraft","aircraft_id"));
    }
}
