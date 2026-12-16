package com.flightdelayinsurance.module.policy.demo;

import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.service.PolicyRule;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class PolicyFlights {
    private PolicyFlights() {}

    static List<Map<String,Object>> available(JdbcTemplate db) {
        var rows=db.queryForList("""
            SELECT CAST(i.flight_id AS CHAR) flightId,CONCAT(c.bts_carrier_code,i.flight_number) flightNo,
              a.airport_code origin,b.airport_code destination,
              COALESCE(a.airport_name,a.airport_code) originName,
              COALESCE(b.airport_name,b.airport_code) destinationName,
              DATE_FORMAT(i.scheduled_departure_local,'%Y-%m-%d %H:%i') departure,
              DATE_FORMAT(i.scheduled_departure_local,'%Y-%m-%dT%H:%i:%s.%f') departureLocal,
              a.time_zone originTimeZone, LPAD(s.scheduled_arrival_hhmm,4,'0') arrival
            FROM flight_identity i JOIN carrier c ON c.carrier_id=i.carrier_id
            JOIN airport a ON a.airport_id=i.origin_airport_id JOIN airport b ON b.airport_id=i.destination_airport_id
            JOIN flight_schedule s ON s.flight_id=i.flight_id AND s.flight_date=i.flight_date
            WHERE i.data_source='SIMULATED' AND s.data_source='SIMULATED' AND s.status='SCHEDULED'
            ORDER BY i.flight_date,i.flight_id LIMIT 50
            """);
        var flights=new ArrayList<Map<String,Object>>();
        for (var row:rows) {
            try {
                var utc=PolicyRule.utc((String)row.remove("departureLocal"),(String)row.get("originTimeZone"));
                row.put("scheduledDepartureUtc",utc.toString());
                flights.add(row);
            } catch (BusinessException unresolved) {
                // 与签发规则一致。夏令时重叠、缺口和缺少时区的行程暂不可投保。
            }
        }
        return flights;
    }
}
