package com.flightdelayinsurance.module.analytics;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.flightdelayinsurance.module.analytics.ReportSql.*;
import static com.flightdelayinsurance.common.Inputs.bad;
import static com.flightdelayinsurance.common.Inputs.id;

/** 静态 BTS 快照。先合计分子、分母，再计算比率，避免将小样本航线与大样本等权。 */
final class RollupSql {
    private RollupSql() {}

    private static final String METRICS = """
        SUM(total) totalFlights,SUM(eligible) eligibleFlights,SUM(eligible-delay_count) onTimeFlights,
        SUM(delay_count) delayedFlights,SUM(cancelled) cancelledFlights,SUM(diverted) divertedFlights,
        SUM(total-eligible-cancelled-diverted) excludedOtherFlights,
        ROUND(SUM(cancelled)/SUM(total),4) cancellationRate,
        ROUND(SUM(eligible-delay_count)/NULLIF(SUM(eligible),0),4) onTimeRate,
        ROUND(SUM(delay_count)/NULLIF(SUM(eligible),0),4) delayRate,
        ROUND(SUM(positive_minutes)/NULLIF(SUM(eligible),0),2) averageArrivalDelayMinutes,
        ROUND(SUM(delayed_minutes)/NULLIF(SUM(delay_count),0),2) averageDelayedFlightMinutes,
        """;
    private static final String WEATHER_METRICS = """
        SUM(weather_known) weatherKnownFlights,SUM(eligible-weather_known) weatherUnknownFlights,
        ROUND(SUM(weather_known)/NULLIF(SUM(eligible),0),4) weatherCoverageRate,
        SUM(weather_events) weatherDelayFlights,
        ROUND(SUM(weather_events)/NULLIF(SUM(weather_known),0),4) weatherDelayRate,
        SUM(severe) defaultSevere,
        """;
    private static final String CAUSE_METRICS = """
        SELECT COALESCE(SUM(delay_count),0) delayedFlights,COALESCE(SUM(cause_known),0) causeKnownFlights,
        COALESCE(SUM(carrier_minutes),0) CARRIER,COALESCE(SUM(weather_minutes),0) WEATHER,
        COALESCE(SUM(nas_minutes),0) NAS,COALESCE(SUM(security_minutes),0) SECURITY,
        COALESCE(SUM(late_minutes),0) LATE_AIRCRAFT
        """;

    static boolean supports(String tool, Map<String,String> filters) {
        if (filters.containsKey("flightNumber")) return false;
        if (ON_TIME.equals(tool) || CAUSES.equals(tool))
            return !filters.containsKey("originAirportId") && !filters.containsKey("destinationAirportId");
        if (filters.containsKey("carrierId")) return false;
        return DELAY.equals(tool) || WEATHER.equals(tool) || RISK.equals(tool);
    }

    private static String range(String grain, LocalDate from, LocalDate to, List<Object> args) {
        args.add(from);
        args.add(to);
        return "(grain='"+grain+"' AND flight_date>=? AND flight_date<?)";
    }

    // 月初至下月初用月汇总，两端不满一个月的部分分别取日汇总。
    private static String routeRange(LocalDate from, LocalDate to, List<Object> args) {
        var first=from.withDayOfMonth(1);
        if (first.isBefore(from)) first=first.plusMonths(1);
        var last=to.withDayOfMonth(1);
        if (!first.isBefore(last)) return range("D",from,to,args);
        var parts=new ArrayList<String>();
        parts.add(range("M",first,last,args));
        if (from.isBefore(first)) parts.add(range("D",from,first,args));
        if (to.isAfter(last)) parts.add(range("D",last,to,args));
        return "("+String.join(" OR ",parts)+")";
    }

    static Plan plan(String tool, Map<String,String> filters, LocalDate from, LocalDate to, int limit, int minimum, int threshold) {
        var args=new ArrayList<Object>();
        String source=" FROM v_analytics_rollup f WHERE ";
        if (ON_TIME.equals(tool) || CAUSES.equals(tool)) {
            source+=range("C",from,to,args);
            if (filters.containsKey("carrierId")) {
                source+=" AND carrier_id=?";
                args.add(id(filters.get("carrierId")));
            }
            if (CAUSES.equals(tool)) return new Plan(CAUSE_METRICS+source+" LIMIT 1",args,Math.min(limit,5));
            String key=switch(filters.getOrDefault("groupBy","CARRIER")) {
                case "DAY" -> "flight_date";
                case "MONTH" -> "DATE_FORMAT(flight_date,'%Y-%m')";
                case "CARRIER" -> "carrier_id";
                default -> throw bad("分组仅支持 CARRIER、DAY、MONTH");
            };
            String dim=key.equals("carrier_id") ? "CAST(carrier_id AS CHAR) carrierId,MAX(bts_carrier_code) carrierCode" : key+" period";
            args.add(limit+1);
            return new Plan("SELECT "+dim+","+METRICS+"SUM(eligible)<30 lowSample"+source+
                    " GROUP BY "+key+" ORDER BY "+key+" LIMIT ?",args,limit);
        }
        boolean weather=WEATHER.equals(tool) || RISK.equals(tool);
        String where=routeRange(from,to,args);
        for (String key : List.of("originAirportId","destinationAirportId")) {
            if (filters.containsKey(key)) {
                where+=" AND "+(key.equals("originAirportId") ? "origin_airport_id" : "destination_airport_id")+"=?";
                args.add(id(filters.get(key)));
            }
        }

        // 每条航线先归并成一行，机场和自定义天气阈值只需各关联一次。
        String denominator=weather ? "SUM(weather_known)" : "SUM(eligible)";
        String routes="SELECT origin_airport_id,destination_airport_id,"+METRICS
                +(weather ? WEATHER_METRICS : "")+denominator+"<30 lowSample FROM v_analytics_rollup_routes WHERE "
                +where+" GROUP BY origin_airport_id,destination_airport_id";
        if (!RISK.equals(tool)) {
            routes+=" HAVING "+denominator+">=?";
            args.add(minimum);
        }
        String joins=" FROM ("+routes+") f LEFT JOIN v_analytics_airports a ON a.airport_id=f.origin_airport_id"
                +" LEFT JOIN v_analytics_airports b ON b.airport_id=f.destination_airport_id";
        String severe="f.defaultSevere";
        boolean minutes = "MINUTES".equals(filters.get("rankBy"));
        if (minutes) {
            joins+="""
                 LEFT JOIN (
                     SELECT origin_airport_id,destination_airport_id,SUM(minutes) totalMinutes
                     FROM v_analytics_weather WHERE flight_date>=? AND flight_date<?
                     GROUP BY origin_airport_id,destination_airport_id
                 ) w ON w.origin_airport_id=f.origin_airport_id AND w.destination_airport_id=f.destination_airport_id
                """;
            args.add(from);
            args.add(to);
        } else if (weather && threshold!=120) {
            joins+="""
                 LEFT JOIN (
                     SELECT origin_airport_id,destination_airport_id,COUNT(*) hits
                     FROM v_analytics_weather WHERE flight_date>=? AND flight_date<? AND minutes>?
                     GROUP BY origin_airport_id,destination_airport_id
                 ) h ON h.origin_airport_id=f.origin_airport_id AND h.destination_airport_id=f.destination_airport_id
                """;
            args.add(from);
            args.add(to);
            args.add(threshold);
            severe="COALESCE(h.hits,0)";
        }
        String fields="""
            SELECT CAST(f.origin_airport_id AS CHAR) originAirportId,CAST(f.destination_airport_id AS CHAR) destinationAirportId,
            a.airport_code originCode,b.airport_code destinationCode,
            CONCAT(CONVERT(a.airport_code USING utf8mb4),'→',CONVERT(b.airport_code USING utf8mb4)) route,
            f.totalFlights,f.eligibleFlights,f.onTimeFlights,f.delayedFlights,f.cancelledFlights,f.divertedFlights,
            f.excludedOtherFlights,f.cancellationRate,f.onTimeRate,f.delayRate,f.averageArrivalDelayMinutes,
            f.averageDelayedFlightMinutes,
            """;
        if (minutes) {
            fields+="f.weatherKnownFlights,f.weatherUnknownFlights,COALESCE(w.totalMinutes,0) weatherMinutes,";
        } else if (weather) {
            fields+="f.weatherKnownFlights,f.weatherUnknownFlights,f.weatherCoverageRate,f.weatherDelayFlights,"
                    +"f.weatherDelayRate,"+severe+" severeWeatherFlights,ROUND("+severe
                    +"/NULLIF(f.weatherKnownFlights,0),4) severeWeatherDelayRate,";
        }
        String query=fields+"f.lowSample"+joins;
        if (RISK.equals(tool)) return new Plan(query+" LIMIT 1",args,1);
        String samples=weather ? "f.weatherKnownFlights" : "f.eligibleFlights";
        String numerator=weather ? severe : "f.delayedFlights";
        args.add(limit+1);
        String rank=minutes ? "weatherMinutes" : numerator+"/"+samples;
        return new Plan(query+" ORDER BY "+rank+" DESC,"+samples
                +" DESC,f.origin_airport_id,f.destination_airport_id LIMIT ?",args,limit);
    }
}
