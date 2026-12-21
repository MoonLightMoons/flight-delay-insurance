package com.flightdelayinsurance.module.flight;

import java.time.*;
import java.util.*;
import java.security.*;
import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import com.flightdelayinsurance.common.Page;
import static com.flightdelayinsurance.common.Inputs.*;
import static com.flightdelayinsurance.common.Sql.*;

@Service
@Profile("business")
public class FlightQuery {
    private final JdbcTemplate db;
    private final byte[] secret=new byte[32];
    public FlightQuery(JdbcTemplate db) {
        this.db=db; new SecureRandom().nextBytes(secret);
    }
    static final String FIELDS="""
        CAST(f.flight_id AS CHAR) flightId,f.flight_date flightDate,CAST(f.carrier_id AS CHAR) carrierId,
        c.bts_carrier_code carrierCode,i.flight_number flightNumber,
        CAST(f.origin_airport_id AS CHAR) originAirportId,a.airport_code originCode,
        CAST(f.destination_airport_id AS CHAR) destinationAirportId,b.airport_code destinationCode,
        f.data_source dataSource,f.status,f.delay_status delayStatus,f.version,
        f.arrival_delay_minutes arrivalDelayMinutes,f.scheduled_departure_local scheduledDepartureLocal,
        f.scheduled_departure_hhmm scheduledDepartureHhmm,f.scheduled_arrival_hhmm scheduledArrivalHhmm,
        a.time_zone originTimeZone,b.time_zone destinationTimeZone,
        DATE_FORMAT(t.departure_at,'%Y-%m-%dT%H:%i:%s.%fZ') scheduledDepartureAt,
        DATE_FORMAT(t.arrival_at,'%Y-%m-%dT%H:%i:%s.%fZ') scheduledArrivalAt,
        DATE_FORMAT(f.actual_departure_at_utc,'%Y-%m-%dT%H:%i:%s.%fZ') actualDepartureAt,
        DATE_FORMAT(f.actual_arrival_at_utc,'%Y-%m-%dT%H:%i:%s.%fZ') actualArrivalAt
        """;
    static final String JOIN="""
        FROM flight_schedule f JOIN flight_identity i ON i.flight_id=f.flight_id AND i.flight_date=f.flight_date
        JOIN carrier c ON c.carrier_id=f.carrier_id JOIN airport a ON a.airport_id=f.origin_airport_id
        JOIN airport b ON b.airport_id=f.destination_airport_id
        LEFT JOIN flight_plan_utc t ON t.flight_id=f.flight_id
        """;
    public Map<String,Object> detail(long id) {
        return one(db,"航班","SELECT "+FIELDS+"""
            ,z.carrier_delay_minutes carrierDelayMinutes,z.weather_delay_minutes weatherDelayMinutes,
            z.nas_delay_minutes nasDelayMinutes,z.security_delay_minutes securityDelayMinutes,
            z.late_aircraft_delay_minutes lateAircraftDelayMinutes
            """+JOIN+"""
            LEFT JOIN flight_delay_cause z ON z.flight_id=f.flight_id
            WHERE f.flight_id=? AND f.flight_date=(SELECT flight_date FROM flight_identity WHERE flight_id=?)
            """,id,id);
    }
    public static final Map<String,String> FILTERS=Map.of("originAirportId","origin_airport_id",
        "destinationAirportId","destination_airport_id","carrierId","carrier_id",
        "flightNumber","flight_number","status","status","delayStatus","delay_status","dataSource","data_source");
    public static void validate(Map<String,String> q) {
        for (String key:FILTERS.keySet()) {
            if (!q.containsKey(key)) continue;
            String value=q.get(key);
            require(switch(key) {
                case "flightNumber" -> value.matches("[A-Z0-9]{1,8}");
                case "status" -> Set.of("SCHEDULED","DEPARTED","CANCELLED","DIVERTED","ARRIVED").contains(value);
                case "delayStatus" -> Set.of("UNKNOWN","DELAYED","ON_TIME").contains(value);
                case "dataSource" -> Set.of("BTS","SIMULATED").contains(value);
                default -> id(value)>0;
            },"航班筛选条件无效");
        }
        require(q.get("originAirportId")==null || !q.get("originAirportId").equals(q.get("destinationAirportId")),
                "起降机场须不同");
    }
    private String sign(String value) {
        try {
            Mac mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret,"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
    // 先用分区键、航班 ID 限定一页，再补充维表和模拟计划，避免对两年的宽行排序。
    private List<Map<String,Object>> pageRows(String source, StringBuilder where, String key, String dir,
                                              List<Object> args, boolean offset) {
        String keys="SELECT "+key+"flight_date,"+key+"flight_id FROM "+source+where+
            " ORDER BY "+key+"flight_date "+dir+","+key+"flight_id "+dir+" LIMIT ?"+(offset ? " OFFSET ?" : "");
        String order="f.flight_date "+dir+",f.flight_id "+dir;
        String sql="WITH page_keys AS ("+keys+") SELECT "+FIELDS+JOIN+
            " JOIN page_keys k ON k.flight_date=f.flight_date AND k.flight_id=f.flight_id ORDER BY "+order;
        return db.queryForList(sql,args.toArray());
    }

    public Map<String,Object> list(Map<String,String> filters,LocalDate start,LocalDate end,Page page) {
        window(start,end,731); validate(filters);
        String dir=filters.getOrDefault("sortOrder","asc");
        require("flightDate".equals(filters.getOrDefault("sortBy","flightDate"))
            && Set.of("asc","desc").contains(dir),"按航班日期升序或降序查询");
        var args=new ArrayList<Object>(List.of(start,end));
        // 有航班号时按标识表的 (flight_number,flight_date,flight_id) 顺序取键。
        boolean numbered=filters.containsKey("flightNumber");
        String key=numbered ? "i." : "f.";
        var where=new StringBuilder(" WHERE "+key+"flight_date>=? AND "+key+"flight_date<?");
        FILTERS.forEach((name,col)->{
            if (filters.containsKey(name)) {
                where.append(" AND ").append(name.equals("flightNumber")?"i.":"f.").append(col).append("=?");
                args.add(name.endsWith("Id")?id(filters.get(name)):filters.get(name));
            }
        });
        String source=numbered ?
            "flight_identity i STRAIGHT_JOIN flight_schedule f ON i.flight_id=f.flight_id AND i.flight_date=f.flight_date" :
            "flight_schedule f";
        String cursor=filters.get("cursor");
        if (cursor==null) {
            require(page.offset()<=10000,"深分页请使用 cursor");
            long total=db.queryForObject("SELECT COUNT(*) FROM "+source+where,Long.class,args.toArray());
            args.add(page.pageSize());args.add(page.offset());
            return page.result(pageRows(source,where,key,dir,args,true),total);
        }
        require(!filters.containsKey("page"),"cursor 与 page 不能同时使用");
        var context=new TreeMap<>(filters);
        context.remove("cursor");
        if (!cursor.isEmpty()) {
            String[] parts=cursor.split(":",-1);
            require(parts.length==3 && parts[0].matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") &&
                    sign(context+"|"+parts[0]+":"+parts[1]).equals(parts[2]),"游标无效，请从第一页开始");
            String op="asc".equals(dir)?">":"<";
            where.append(" AND ("+key+"flight_date"+op+"? OR ("+key+"flight_date=? AND "+key+"flight_id"+op+"?))");
            args.add(parts[0]);args.add(parts[0]);args.add(id(parts[1]));
        }
        args.add(page.pageSize()+1);
        var rows=pageRows(source,where,key,dir,args,false);
        boolean more=rows.size()>page.pageSize();
        String next=null;
        if (more) {
            rows.removeLast();
            var last=rows.getLast();
            String cursorKey=last.get("flightDate")+":"+last.get("flightId");
            next=cursorKey+":"+sign(context+"|"+cursorKey);
        }
        var result=new LinkedHashMap<String,Object>();
        result.put("items",rows);result.put("hasMore",more);result.put("nextCursor",next);result.put("pageSize",page.pageSize());
        return result;
    }
}
