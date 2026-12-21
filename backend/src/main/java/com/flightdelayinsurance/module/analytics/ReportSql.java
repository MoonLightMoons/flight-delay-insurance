package com.flightdelayinsurance.module.analytics;

import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import com.flightdelayinsurance.module.flight.FlightQuery;
import static com.flightdelayinsurance.common.Inputs.*;

/** 工具只能选择固定 SELECT 模板，字段名、排序、聚合和表名均由后端定义。 */
final class ReportSql {
    static final String SEARCH="search_flights", ON_TIME="get_on_time_rates", DELAY="get_route_delay_rates",
            CAUSES="get_delay_causes", WEATHER="get_severe_weather_routes", CASH="get_settlement_ratios", RISK="route_risk";
    static final List<String> CAUSE_TYPES=List.of("CARRIER","WEATHER","NAS","SECURITY","LATE_AIRCRAFT");
    record Plan(String sql,List<Object> params,int limit) {}
    private static final String ROUTE_FIELDS="""
        CAST(f.origin_airport_id AS CHAR) originAirportId,CAST(f.destination_airport_id AS CHAR) destinationAirportId,
        MAX(f.origin_code) originCode,MAX(f.destination_code) destinationCode,
        CONCAT(CONVERT(MAX(f.origin_code) USING utf8mb4),'→',CONVERT(MAX(f.destination_code) USING utf8mb4)) route,
        """;
    private static final String BASIC="""
        COUNT(*) totalFlights,COUNT(m) eligibleFlights,COUNT(IF(m<15,1,NULL)) onTimeFlights,
        COUNT(IF(m>=15,1,NULL)) delayedFlights,SUM(status='CANCELLED') cancelledFlights,SUM(status='DIVERTED') divertedFlights,
        COUNT(*)-COUNT(m)-SUM(status IN ('CANCELLED','DIVERTED')) excludedOtherFlights,
        ROUND(SUM(status='CANCELLED')/COUNT(*),4) cancellationRate,
        ROUND(AVG(m<15),4) onTimeRate,ROUND(AVG(m>=15),4) delayRate,
        ROUND(AVG(GREATEST(m,0)),2) averageArrivalDelayMinutes,
        ROUND(AVG(IF(m>=15,m,NULL)),2) averageDelayedFlightMinutes,
        """;
    private static final String WEATHER_FIELDS="""
        COUNT(w) weatherKnownFlights,COUNT(m)-COUNT(w) weatherUnknownFlights,
        ROUND(COUNT(w)/NULLIF(COUNT(m),0),4) weatherCoverageRate,
        COUNT(IF(w>0,1,NULL)) weatherDelayFlights,ROUND(AVG(w>0),4) weatherDelayRate,
        COUNT(IF(w>?,1,NULL)) severeWeatherFlights,ROUND(AVG(w>?),4) severeWeatherDelayRate,
        """;
    private static final String CASH_FIELDS="""
        currency,SUM(premium_count) premiumCount,SUM(payout_count) payoutCount,
        CAST(SUM(premium_amount) AS CHAR) premiumAmount,CAST(SUM(payout_amount) AS CHAR) payoutAmount,
        ROUND(SUM(payout_amount)/NULLIF(SUM(premium_amount),0),4) cashPayoutRatio
        FROM %s WHERE settled_on>=? AND settled_on<? AND currency=?
        GROUP BY %s,currency ORDER BY %s LIMIT ?
        """;
    private final Map<String,String> q;
    private final ArrayList<Object> args=new ArrayList<>();
    private int limit;

    ReportSql(Map<String,String> filters) { this.q=filters; }
    private int number(String name,int fallback,int min,int max) {
        String value=q.getOrDefault(name,String.valueOf(fallback));
        require(value!=null && value.matches("[0-9]{1,9}"),name+" 参数错误");
        int n=Integer.parseInt(value);
        require(n>=min && n<=max,name+" 越界");
        return n;
    }
    private void validate(String tool) {
        var allowed=new HashSet<>(List.of("dateFrom","dateTo","limit"));
        if (!tool.equals(CASH)) allowed.addAll(List.of("originAirportId","destinationAirportId","carrierId"));
        switch(tool) {
            case SEARCH -> allowed.addAll(List.of("status","flightNumber"));
            case ON_TIME -> allowed.addAll(List.of("flightNumber","groupBy"));
            case CASH -> allowed.addAll(List.of("currency","groupBy"));
            case WEATHER -> allowed.addAll(List.of("minSampleCount","weatherThresholdMinutes","rankBy"));
            case DELAY -> allowed.add("minSampleCount");
            case RISK -> require(q.containsKey("originAirportId") && q.containsKey("destinationAirportId"),"请指定起降机场");
            case CAUSES -> { }
            default -> throw forbidden();
        }
        require(allowed.containsAll(q.keySet()) && q.values().stream().noneMatch(Objects::isNull),"查询含未授权参数或空值");
        require(Set.of("MINUTES","RATE").contains(q.getOrDefault("rankBy","RATE")),"天气排名仅支持 MINUTES、RATE");
        FlightQuery.validate(q);
        if (ON_TIME.equals(tool) && q.containsKey("flightNumber")) require(q.containsKey("carrierId"),"航班号需同时指定航司");
    }
    Plan plan(String tool) {
        return plan(tool,false,false);
    }
    Plan plan(String tool, boolean useRollup, boolean interactive) {
        args.clear();
        validate(tool);
        LocalDate start,end;
        try {
            start=LocalDate.parse(q.getOrDefault("dateFrom",""));
            end=LocalDate.parse(q.getOrDefault("dateTo",""));
        } catch (DateTimeParseException e) { throw bad("请提供合法的 dateFrom 和 dateTo"); }
        window(start,end,731);
        boolean daily=interactive && "DAY".equals(q.get("groupBy")) && (ON_TIME.equals(tool) || CASH.equals(tool));
        int maxRows=daily ? 731 : 100;
        limit=number("limit",WEATHER.equals(tool)?5:DELAY.equals(tool)?10:SEARCH.equals(tool)?20:maxRows,1,maxRows);
        boolean minutes = "MINUTES".equals(q.get("rankBy"));
        int minimum = number("minSampleCount",minutes ? 1 : 30,1,999999999);
        if (useRollup && RollupSql.supports(tool,q)) {
            return RollupSql.plan(tool,q,start,end,limit,minimum,
                    number("weatherThresholdMinutes",120,0,1440));
        }
        args.add(start);args.add(end);
        if (CASH.equals(tool)) {
            require("CNY".equals(q.get("currency")),"仅支持 CNY");
            String group=switch(q.getOrDefault("groupBy","MONTH")) {
                case "MONTH" -> "DATE_FORMAT(settled_on,'%Y-%m')";
                case "DAY" -> "settled_on";
                case "PRODUCT" -> "product_code";
                default -> throw bad("按日、月或产品分组");
            };
            args.add("CNY");args.add(limit+1);
            boolean product=group.equals("product_code");
            String view=product ? "v_analytics_settlement_product" : "v_analytics_settlement_daily";
            if (useRollup && product) view="v_analytics_settlement_product_daily";
            String key=product ? "productCode" : "period";
            return new Plan("SELECT "+group+" "+key+","+CASH_FIELDS.formatted(view,key,key),args,limit);
        }
        StringBuilder where=new StringBuilder(" WHERE v.flight_date>=? AND v.flight_date<?");
        FlightQuery.FILTERS.forEach((key,col)->{
            if (!q.containsKey(key)) return;
            where.append(" AND v.").append(col).append("=?");
            args.add(key.endsWith("Id")?id(q.get(key)):q.get(key));
        });
        if (SEARCH.equals(tool)) {
            args.add(limit+1);
            // 按航班号检索允许优化器从标识表的小范围索引开始。
            String select=q.containsKey("flightNumber") ? "SELECT " : "SELECT STRAIGHT_JOIN ";
            return new Plan(select+"""
                CAST(v.flight_id AS CHAR) flightId,v.flight_date flightDate,v.flight_number flightNumber,
                v.bts_carrier_code carrierCode,v.origin_code originCode,v.destination_code destinationCode,
                v.status,v.arrival_delay_minutes arrivalDelayMinutes FROM v_analytics_flights v
                """+where+" ORDER BY v.flight_date,v.flight_id LIMIT ?",args,limit);
        }
        boolean causes=CAUSES.equals(tool),weather=WEATHER.equals(tool) || RISK.equals(tool);
        String source=" FROM (SELECT v.*,IF(v.status='ARRIVED',v.arrival_delay_minutes,NULL) m";
        if (causes || weather) source+="""
            ,CASE WHEN v.status='ARRIVED' AND v.arrival_delay_minutes<15 THEN 0
                WHEN v.status='ARRIVED' AND v.arrival_delay_minutes>=15 THEN d.weather_delay_minutes END w,
            d.carrier_delay_minutes,d.weather_delay_minutes,d.nas_delay_minutes,d.security_delay_minutes,d.late_aircraft_delay_minutes,
            (v.status='ARRIVED' AND v.arrival_delay_minutes>=15 AND d.carrier_delay_minutes IS NOT NULL
                AND d.weather_delay_minutes IS NOT NULL AND d.nas_delay_minutes IS NOT NULL
                AND d.security_delay_minutes IS NOT NULL AND d.late_aircraft_delay_minutes IS NOT NULL) known
            """;
        source+=" FROM v_analytics_flights v";
        if (causes || weather) source+=" LEFT JOIN v_analytics_delay_causes d ON d.flight_id=v.flight_id";
        source+=where+") f ";
        if (causes) {
            StringBuilder fields=new StringBuilder("SELECT COUNT(IF(m>=15,1,NULL)) delayedFlights,COUNT(IF(known,1,NULL)) causeKnownFlights");
            for (String type:CAUSE_TYPES)
                fields.append(",COALESCE(SUM(IF(known,").append(type.toLowerCase(Locale.ROOT))
                      .append("_delay_minutes,0)),0) ").append(type);
            return new Plan(fields+source+" LIMIT 1",args,Math.min(limit,5));
        }
        if (ON_TIME.equals(tool)) {
            String key=switch(q.getOrDefault("groupBy","CARRIER")) {
                case "DAY" -> "f.flight_date";
                case "MONTH" -> "DATE_FORMAT(f.flight_date,'%Y-%m')";
                case "CARRIER" -> "f.carrier_id";
                default -> throw bad("分组仅支持 CARRIER、DAY、MONTH");
            };
            String dim=key.equals("f.carrier_id")?"CAST(f.carrier_id AS CHAR) carrierId,MAX(f.bts_carrier_code) carrierCode":key+" period";
            args.add(limit+1);
            return new Plan("SELECT "+dim+","+BASIC+"COUNT(m)<30 lowSample"+source+" GROUP BY "+key+" ORDER BY "+key+" LIMIT ?",args,limit);
        }
        String denominator=weather?"COUNT(w)":"COUNT(m)";
        String sql="SELECT "+ROUTE_FIELDS+BASIC+(minutes?"SUM(w) weatherMinutes,":weather?WEATHER_FIELDS:"")+denominator+"<30 lowSample"+source+
                " GROUP BY f.origin_airport_id,f.destination_airport_id";
        int threshold=number("weatherThresholdMinutes",120,0,1440);
        if (weather && !minutes) { args.addFirst(threshold);args.addFirst(threshold); }
        if (!RISK.equals(tool)) {
            sql+=" HAVING "+denominator+">=? ORDER BY ";
            args.add(minimum);
            if (minutes) sql+="SUM(w)";
            else if (weather) { sql+="AVG(w>?)";args.add(threshold); }
            else sql+="AVG(m>=15)";
            sql+=" DESC,"+denominator+" DESC,f.origin_airport_id,f.destination_airport_id";
        }
        args.add(limit+1);
        return new Plan(sql+" LIMIT ?",args,limit);
    }
}
