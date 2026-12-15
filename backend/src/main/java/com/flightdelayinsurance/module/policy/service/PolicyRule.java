package com.flightdelayinsurance.module.policy.service;

import com.flightdelayinsurance.common.exception.BusinessException;
import java.time.*;
import org.springframework.http.HttpStatus;

public final class PolicyRule {
    private PolicyRule() {}
    public static Instant utc(String value, String zone) {
        if (zone != null && ZoneId.getAvailableZoneIds().contains(zone)) {
            try {
                var local = LocalDateTime.parse(value);
                var offsets = ZoneId.of(zone).getRules().getValidOffsets(local);
                if (offsets.size() == 1) return local.toInstant(offsets.getFirst());
            } catch (DateTimeException ignored) { }
        }
        throw conflict("机场时区或起飞时间不明确，请核验航班");
    }
    public static void checkSale(String product,String flight,Instant departure,int cutoff,Instant now) {
        if (!"ACTIVE".equals(product)) throw conflict("该版产品未在售");
        if (!"SCHEDULED".equals(flight)) throw conflict("仅计划航班可投保");
        if (!now.isBefore(departure.minusSeconds(cutoff*60L))) throw conflict("已到投保截止时间");
    }
    public static BusinessException conflict(String reason) {
        return new BusinessException(HttpStatus.CONFLICT,reason);
    }
}
