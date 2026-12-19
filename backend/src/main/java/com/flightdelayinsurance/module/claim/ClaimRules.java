package com.flightdelayinsurance.module.claim;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;

public final class ClaimRules {
    private ClaimRules() {}
    public record Decision(String status,String reason,BigDecimal amount) {}
    public static Decision manual() { return new Decision("PENDING","MANUAL_REVIEW",BigDecimal.ZERO); }
    private static Decision reject(String reason) { return new Decision("REJECTED",reason,BigDecimal.ZERO); }
    public static Decision evaluate(JsonNode t,String policyStatus,Instant start,Instant end,Instant occurred,
                                    String flightStatus,Integer minutes,boolean refundVerified) {
        if (!Set.of("ACTIVE","EXPIRED").contains(policyStatus) || start==null || end==null || occurred==null
            || t==null || !t.path("termsVersion").asText("").matches("[0-9]{1,8}[.][0-9]{1,8}")
            || !"ARRIVAL_DELAY_MINUTES_GTE".equals(t.path("metric").asText())
            || !"ONE_PAYOUT_PER_POLICY".equals(t.path("combination").asText())
            || !"CANCELLED".equals(t.path("cancelRule").asText())
            || !"CNY".equals(t.path("currency").asText()) || t.path("exclusionText").asText("").isBlank()
            || !t.path("delayThresholdMinutes").isInt()) return manual();
        int threshold=t.get("delayThresholdMinutes").intValue();
        String delay=t.path("payoutAmount").asText(""), cancel=t.path("cancellationAmount").asText("");
        if (threshold<1 || threshold>1440 || !delay.matches("[0-9]{1,17}[.][0-9]{2}")
                || !cancel.matches("[0-9]{1,17}[.][0-9]{2}") || new BigDecimal(delay).signum()<=0) return manual();
        if (occurred.isBefore(start) || !occurred.isBefore(end)) return reject("OUT_OF_WINDOW");
        if (refundVerified) return reject("REFUND");
        if ("CANCELLED".equals(flightStatus)) {
            var amount=new BigDecimal(cancel);
            return amount.signum()>0 ? new Decision("APPROVED","CANCELLATION",amount) : reject("NO_CANCELLATION_COVER");
        }
        if (!"ARRIVED".equals(flightStatus) || minutes==null) return manual();
        if (minutes<threshold) return reject("BELOW_THRESHOLD");
        return new Decision("APPROVED","DELAY",new BigDecimal(delay));
    }
}
