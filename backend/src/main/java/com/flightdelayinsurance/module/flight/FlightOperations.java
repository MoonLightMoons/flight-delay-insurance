package com.flightdelayinsurance.module.flight;

import java.time.*;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flightdelayinsurance.common.Transactions;
import com.flightdelayinsurance.module.policy.service.PolicyRule;
import com.flightdelayinsurance.module.system.Actor;
import jakarta.validation.constraints.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static com.flightdelayinsurance.common.Inputs.*;
import static com.flightdelayinsurance.common.Sql.*;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.conflict;

@Service
@Profile("business")
public class FlightOperations {
    public record Plan(String carrierId,@NotNull @Pattern(regexp="[A-Z0-9]{1,8}") String flightNumber,
        String originAirportId,String destinationAirportId,String aircraftId,
        @NotNull Instant scheduledDepartureAt,@NotNull Instant scheduledArrivalAt) {}
    public record Change(@NotNull @PositiveOrZero Long version,@NotBlank String status,@NotNull Instant occurredAt,
        Integer arrivalDelayMinutes,@Pattern(regexp="[A-D]") String cancellationCode,
        @Size(max=256) String correctionReason) {}
    public record Event(String eventId,String flightId,long version,String status,Integer arrivalDelayMinutes,
                        Instant occurredAt) {}
    private final JdbcTemplate db;
    private final Transactions tx;
    private final ObjectMapper json;
    public FlightOperations(JdbcTemplate db,Transactions tx,ObjectMapper json) {
        this.db=db;this.tx=tx;this.json=json;
    }
    private ZoneId zone(long airport) {
        String zone=(String)one(db,"机场","SELECT time_zone FROM airport WHERE airport_id=?",airport).get("time_zone");
        if (zone==null || !ZoneId.getAvailableZoneIds().contains(zone)) throw conflict("机场时区待核验");
        return ZoneId.of(zone);
    }
    private static int minutes(Duration diff) {
        long value=diff.toMinutes();
        require(value>=Integer.MIN_VALUE && value<=Integer.MAX_VALUE,"实际时刻超出可计算范围");
        return (int)value;
    }
    private static int clock(Instant at,ZoneId zone) {
        return at.atZone(zone).getHour()*100+at.atZone(zone).getMinute();
    }
    private static LocalDateTime utc(Instant at) { return LocalDateTime.ofInstant(at,ZoneOffset.UTC); }
    public long create(Plan p,Actor operator) {
        operator.allow(Actor.OPS);
        long origin=id(p.originAirportId()), dest=id(p.destinationAirportId()),carrier=id(p.carrierId());
        Long aircraft=p.aircraftId()==null?null:id(p.aircraftId());
        Instant dep=p.scheduledDepartureAt(),arr=p.scheduledArrivalAt();
        require(utc(dep).getYear()>=1001 && utc(arr).getYear()<9999 && origin!=dest && dep.isBefore(arr) && Duration.between(dep,arr).compareTo(Duration.ofDays(2))<=0
                && dep.getNano()==0 && arr.getNano()==0 && dep.getEpochSecond()%60==0 && arr.getEpochSecond()%60==0,
                "请核对机场和计划时刻，计划时间精确到分钟，航程最多 48 小时");
        return tx.run(()->{
            var from=zone(origin); var to=zone(dest);
            var local=LocalDateTime.ofInstant(dep,from);
            PolicyRule.utc(local.toString(),from.getId());
            if (aircraft!=null) one(db,"飞机","SELECT aircraft_id FROM aircraft WHERE aircraft_id=? FOR SHARE",aircraft);
            long fid=insert(db,"""
                INSERT INTO flight_identity(data_source,flight_date,carrier_id,flight_number,origin_airport_id,
                    destination_airport_id,scheduled_departure_local) VALUES ('SIMULATED',?,?,?,?,?,?)
                """,local.toLocalDate(),carrier,p.flightNumber(),origin,dest,local);
            db.update("""
                INSERT INTO flight_schedule(flight_id,flight_date,carrier_id,origin_airport_id,destination_airport_id,
                    aircraft_id,scheduled_departure_local,scheduled_departure_hhmm,scheduled_arrival_hhmm,
                    data_source,status,delay_status) VALUES (?,?,?,?,?,?,?,?,?,'SIMULATED','SCHEDULED','UNKNOWN')
                """,fid,local.toLocalDate(),carrier,origin,dest,aircraft,local,clock(dep,from),clock(arr,to));
            db.update("INSERT INTO flight_plan_utc(flight_id,departure_at,arrival_at,created_by) VALUES (?,?,?,?)",
                      fid,utc(dep),utc(arr),id(operator.userId()));
            return fid;
        });
    }
    public Event change(long fid,Change input,Actor operator) {
        operator.allow(Actor.OPS);
        require(utc(input.occurredAt()).getYear()>=1001 && utc(input.occurredAt()).getYear()<9999
                && input.occurredAt().getNano()%1000000==0,"请核对事件日期，精度最多为毫秒");
        return tx.run(()->apply(fid,input,operator.ref()));
    }
    private Event apply(long fid,Change in,String operator) {
        var identity=one(db,"航班","SELECT flight_date,data_source FROM flight_identity WHERE flight_id=?",fid);
        if (!"SIMULATED".equals(identity.get("data_source"))) throw forbidden();
        var day=identity.get("flight_date");
        var f=one(db,"模拟航班","""
            SELECT status,version,origin_airport_id,destination_airport_id,actual_departure_at_utc,
                scheduled_departure_local FROM flight_schedule
            WHERE flight_date=? AND flight_id=? AND data_source='SIMULATED' FOR UPDATE
            """,day,fid);
        if (number(f,"version")!=in.version()) throw conflict("航班已变更，请刷新版本");
        String previous=(String)f.get("status"),target=in.status();
        FlightRules.transition(previous,target,in.correctionReason());
        boolean arrived="ARRIVED".equals(target), departed="DEPARTED".equals(target);
        require(arrived || in.arrivalDelayMinutes()==null,"仅到达事件可填写到达延误");
        require("CANCELLED".equals(target) || in.cancellationCode()==null,"取消代码与状态不符");
        var origin=zone(number(f,"origin_airport_id"));
        var dest=zone(number(f,"destination_airport_id"));
        var actual=utc(in.occurredAt());
        var dep=(LocalDateTime)f.get("actual_departure_at_utc");
        if (dep!=null && !departed) require(!actual.isBefore(dep),"事件时间早于实际起飞时间");
        Integer delay=in.arrivalDelayMinutes(), departureDelay=null;
        if (departed) {
            var local=(LocalDateTime)f.get("scheduled_departure_local");
            departureDelay=minutes(Duration.between(PolicyRule.utc(local.toString(),origin.getId()),in.occurredAt()));
        }
        if (arrived) {
            var plans=db.queryForList("SELECT arrival_at FROM flight_plan_utc WHERE flight_id=?",LocalDateTime.class,fid);
            if (!plans.isEmpty()) {
                int computed=minutes(Duration.between(plans.getFirst(),actual));
                require(delay==null || delay==computed,"延误分钟与计划、实际时刻不符");
                delay=computed;
            }
        }
        if (db.update("""
            UPDATE flight_schedule SET status=?,delay_status=?,version=version+1,
            actual_departure_at_utc=COALESCE(?,actual_departure_at_utc),
            actual_departure_hhmm=COALESCE(?,actual_departure_hhmm),
            departure_delay_minutes=COALESCE(?,departure_delay_minutes),
            actual_arrival_at_utc=?,actual_arrival_hhmm=?,arrival_delay_minutes=?,cancellation_code=?
            WHERE flight_date=? AND flight_id=? AND version=? AND data_source='SIMULATED'
            """,target,FlightRules.delayLabel(target,delay),departed?actual:null,departed?clock(in.occurredAt(),origin):null,
            departureDelay,arrived?actual:null,arrived?clock(in.occurredAt(),dest):null,delay,in.cancellationCode(),
            day,fid,in.version())!=1) throw conflict("航班版本冲突");
        var detail=json.valueToTree(in);
        long version=in.version()+1;
        long event=insert(db,"""
            INSERT INTO flight_operation_log(flight_id,version,operator_ref,previous_status,status,change_detail,occurred_at)
            VALUES(?,?,?,?,?,?,?)
            """,fid,version,operator,previous,target,
            ((com.fasterxml.jackson.databind.node.ObjectNode)detail).put("arrivalDelayMinutes",delay).toString(),actual);
        if (!departed) db.update("INSERT INTO claim_dispatch(event_id) VALUES(?)",event);
        return new Event(""+event,""+fid,version,target,delay,in.occurredAt());
    }
}
