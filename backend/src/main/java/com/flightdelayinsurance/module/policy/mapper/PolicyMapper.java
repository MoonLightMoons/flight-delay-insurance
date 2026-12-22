package com.flightdelayinsurance.module.policy.mapper;

import org.apache.ibatis.annotations.*;
import java.util.*;
import java.time.LocalDateTime;

@Mapper
public interface PolicyMapper {
    // 只有实际理赔与同一保单的赔款流水相符，才向旅客确认到账。
    @Select("""
        SELECT c.status AS claimStatus, c.reason_code AS reasonCode, CAST(c.payout_amount AS CHAR) AS amount,
               CAST(t.amount AS CHAR) AS credited
        FROM insurance_policy p JOIN insurance_claim c ON c.policy_id=p.policy_id
        LEFT JOIN fund_transaction t ON t.claim_id=c.claim_id AND t.policy_id=p.policy_id
            AND t.business_type='PAYOUT' AND t.currency=p.currency
        WHERE p.policy_id=#{policyId} AND p.passenger_id=#{passengerId}
        """)
    Map<String,Object> questionClaim(long policyId,long passengerId);

    String COLUMNS = """
        CAST(product_id AS CHAR) productId, CAST(reserve_id AS CHAR) reserveId,
         product_code productCode, product_name productName, terms_version termsVersion,
         CAST(premium_amount AS CHAR) premiumAmount, currency, cutoff_minutes cutoffMinutes,
         delay_threshold_minutes delayThresholdMinutes, CAST(payout_amount AS CHAR) payoutAmount,
         CAST(cancellation_amount AS CHAR) cancellationAmount, coverage_hours coverageHours,
         exclusion_text exclusionText, status
        """;
    String PRODUCT="SELECT "+COLUMNS+" FROM insurance_product ";
    @Select(PRODUCT+" WHERE product_id=#{id} FOR SHARE")
    Map<String,Object> product(long id);

    @Select(PRODUCT+" WHERE product_id=#{id}")
    Map<String,Object> questionProduct(long id);

    @Select("""
        SELECT i.origin_airport_id AS origin,i.destination_airport_id AS destination,
            s.status AS flightStatus, s.arrival_delay_minutes AS arrivalDelayMinutes,
            DATE_FORMAT(i.scheduled_departure_local,'%Y-%m-%dT%H:%i:%s.%f') AS departureLocal,
            a.time_zone AS timeZone,
            DATE_FORMAT(COALESCE((SELECT h.occurred_at FROM flight_operation_log h
                WHERE h.flight_id=s.flight_id AND h.status IN ('ARRIVED','CANCELLED','DIVERTED')
                ORDER BY h.version LIMIT 1),s.actual_arrival_at_utc),'%Y-%m-%dT%H:%i:%s.%fZ') AS occurredAt
        FROM flight_identity i JOIN flight_schedule s
            ON s.flight_date=i.flight_date AND s.flight_id=i.flight_id AND s.data_source=i.data_source
        JOIN airport a ON a.airport_id=i.origin_airport_id
        WHERE i.flight_id=#{id} AND (i.data_source='SIMULATED' OR (#{ownedPolicy} AND i.data_source='BTS'))
        """)
    Map<String,Object> questionFlight(long id, boolean ownedPolicy);

    @Select(PRODUCT+" WHERE status='ACTIVE' ORDER BY product_id LIMIT #{offset},#{size}")
    List<Map<String,Object>> products(long offset,int size);

    @Select("SELECT COUNT(*) FROM insurance_product WHERE status='ACTIVE'")
    long onSale();

    @Insert("""
        INSERT INTO insurance_product(reserve_id,product_code,product_name,terms_version,premium_amount,
         cutoff_minutes,delay_threshold_minutes,payout_amount,cancellation_amount,coverage_hours,exclusion_text)
        VALUES(#{reserveId},#{productCode},#{productName},#{termsVersion},#{premiumAmount},
         #{cutoffMinutes},#{delayThresholdMinutes},#{payoutAmount},#{cancellationAmount},#{coverageHours},#{exclusionText})
        """)
    @Options(useGeneratedKeys=true,keyProperty="productId")
    int draft(Map<String,Object> product);

    @Update("""
        UPDATE insurance_product SET status=#{status} WHERE product_id=#{id} AND
        ((status='DRAFT' AND #{status}='ACTIVE') OR (status='ACTIVE' AND #{status}='INACTIVE'))
        """)
    int change(long id,String status);

    @Select("SELECT status FROM passenger WHERE passenger_id=#{uid} FOR UPDATE")
    String lockPassenger(long uid);

    @Select("""
        SELECT policy_id policyId,request_hash requestHash
        FROM insurance_policy WHERE passenger_id=#{uid} AND request_id=#{key}
        """)
    Map<String,Object> previous(long uid,String key);

    @Select("SELECT policy_id FROM insurance_policy WHERE passenger_id=#{uid} AND flight_id=#{fid}")
    Long existing(long uid,long fid);

    @Select("""
        SELECT DATE_FORMAT(i.scheduled_departure_local,'%Y-%m-%dT%H:%i:%s.%f') departureLocal,
            a.time_zone timeZone, CAST(i.flight_date AS CHAR) flightDate
        FROM flight_identity i JOIN airport a ON i.origin_airport_id=a.airport_id
        WHERE i.flight_id=#{fid} AND i.data_source='SIMULATED' FOR SHARE
        """)
    Map<String,Object> flight(long fid);

    @Select("""
        SELECT status FROM flight_schedule WHERE flight_date=#{date} AND flight_id=#{fid}
            AND data_source='SIMULATED' FOR SHARE
        """)
    String flightStatus(String date,long fid);

    @Select("SELECT UTC_TIMESTAMP(3)")
    LocalDateTime now();

    @Insert("""
        INSERT INTO insurance_policy(passenger_id,flight_id,product_id,reserve_id,request_id,
            request_hash,premium_amount,currency,terms_snapshot,created_at,expires_at)
        VALUES (#{uid},#{fid},#{productId},#{reserveId},#{key},#{hash},#{premiumAmount},
            #{currency},#{snapshot},#{createdAt},#{expiresAt})
        """)
    @Options(useGeneratedKeys=true,keyProperty="policyId")
    int create(Map<String,Object> data);

    @Update("""
        UPDATE insurance_policy SET status='ACTIVE',effective_at=UTC_TIMESTAMP(3)
        WHERE policy_id=#{pid} AND status='PENDING' AND UTC_TIMESTAMP(3)<#{cutoff}
        """)
    int activate(long pid,LocalDateTime cutoff);

    String FILTER = """
        FROM insurance_policy WHERE 1=1
        <if test="uid != null"> AND passenger_id=#{uid} </if>
        <if test="status != null"> AND status=#{status} </if>
        <if test="start != null"> AND created_at &gt;= #{start} </if>
        <if test="end != null"> AND created_at &lt; #{end} </if>
        """;
    @Select("<script>SELECT COUNT(*) "+FILTER+"</script>")
    long count(Map<String,Object> args);

    @Select("""
        <script>SELECT CAST(policy_id AS CHAR) policyId,CAST(flight_id AS CHAR) flightId,
        CAST(product_id AS CHAR) productId,status,CAST(premium_amount AS CHAR) premiumAmount,
        DATE_FORMAT(created_at,'%Y-%m-%dT%H:%i:%s.%fZ') createdAt
        """+FILTER+"""
        <choose><when test="asc">ORDER BY created_at,policy_id</when>
        <otherwise>ORDER BY created_at DESC,policy_id DESC</otherwise></choose>
        LIMIT #{offset},#{size}</script>
        """)
    List<Map<String,Object>> history(Map<String,Object> args);

    String DETAIL_FIELDS = """
        SELECT CAST(policy_id AS CHAR) policyId,CAST(passenger_id AS CHAR) passengerId,
          CAST(flight_id AS CHAR) flightId,CAST(product_id AS CHAR) productId,CAST(reserve_id AS CHAR) reserveId,
          CAST(premium_amount AS CHAR) premiumAmount,currency,status,CAST(terms_snapshot AS CHAR) termsSnapshot,
          DATE_FORMAT(created_at,'%Y-%m-%dT%H:%i:%s.%fZ') createdAt,
          DATE_FORMAT(effective_at,'%Y-%m-%dT%H:%i:%s.%fZ') effectiveAt,
          DATE_FORMAT(expires_at,'%Y-%m-%dT%H:%i:%s.%fZ') expiresAt
        FROM insurance_policy WHERE policy_id=#{pid}
        """;
    @Select(DETAIL_FIELDS+" AND passenger_id=#{uid}")
    Map<String,Object> detail(long uid,long pid);
    @Select(DETAIL_FIELDS)
    Map<String,Object> detailForAdmin(long pid);
}
