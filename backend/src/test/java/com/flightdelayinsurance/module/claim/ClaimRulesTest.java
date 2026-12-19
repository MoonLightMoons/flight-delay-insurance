package com.flightdelayinsurance.module.claim;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class ClaimRulesTest {
    static final Instant start=Instant.parse("2026-12-17T01:00:00Z"), end=start.plusSeconds(86400);
    static final String terms="""
        {"termsVersion":"1.0","metric":"ARRIVAL_DELAY_MINUTES_GTE","currency":"CNY",
        "delayThresholdMinutes":120,"payoutAmount":"200.00","cancellationAmount":"150.00",
        "exclusionText":"主动退票除外","combination":"ONE_PAYOUT_PER_POLICY","cancelRule":"CANCELLED"}
        """;

    private ClaimRules.Decision result(String state,Integer delay,Instant at,String json) throws Exception {
        return ClaimRules.evaluate(new ObjectMapper().readTree(json),"EXPIRED",start,end,at,state,delay,false);
    }
    @Test void usesTheSnapshotAndSignedArrivalDelay() throws Exception {
        for (int m : new int[]{-3,0,14,15,119}) assertEquals("REJECTED",result("ARRIVED",m,start,terms).status());
        assertEquals("200.00",result("ARRIVED",120,start,terms).amount().toPlainString());
        assertEquals("APPROVED",result("ARRIVED",121,start,terms).status());
        assertEquals("REJECTED",result("ARRIVED",121,start,terms.replace("120","180")).status());
        assertEquals("150.00",result("CANCELLED",222,start,terms).amount().toPlainString());
        assertEquals("REJECTED",result("CANCELLED",222,start,terms.replace("150.00","0.00")).status());
    }
    @Test void distinguishesUnknownAndUncoveredEvents() throws Exception {
        assertEquals("OUT_OF_WINDOW",result("ARRIVED",120,end,terms).reason());
        assertEquals("OUT_OF_WINDOW",result("ARRIVED",120,start.minusMillis(1),terms).reason());
        assertEquals("PENDING",result("ARRIVED",null,start,terms).status());
        assertEquals("PENDING",result("ARRIVED",230,null,terms).status());
        assertEquals("PENDING",result("DIVERTED",300,start,terms).status());
        assertEquals("PENDING",result("ARRIVED",180,start,"{}").status());
        assertEquals("PENDING",result("ARRIVED",180,start,terms.replace("200.00","-1.00")).status());
        assertEquals("REFUND",ClaimRules.evaluate(new ObjectMapper().readTree(terms),
            "ACTIVE",start,end,start,"ARRIVED",120,true).reason());
    }
}
