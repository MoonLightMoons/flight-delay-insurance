package com.flightdelayinsurance.module.policy.demo;

import com.flightdelayinsurance.module.policy.PolicyInput;
import com.flightdelayinsurance.module.policy.service.PolicyInquiry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flightdelayinsurance.module.policy.mapper.PolicyMapper;
import com.flightdelayinsurance.module.policy.service.PolicyService;
import org.junit.jupiter.api.Test;

import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PolicyQuestionTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PolicyMapper mapper = mock(PolicyMapper.class);
    private final PolicyService service = mock(PolicyService.class);
    private final PolicyController controller = new PolicyController(mapper,service,null,json,null);

    @Test void ownedPolicyUsesOriginalTermsAndBoundFlightOnly() {
        when(service.detail(1L,12L)).thenReturn(Map.of("flightId","56","passengerId","1",
            "termsSnapshot",Map.of("termsVersion","1.0","payoutAmount","200.00","reserveId","1"),
            "status","ACTIVE","effectiveAt","2026-01-01T01:00:00Z","expiresAt","2026-01-03T01:00:00Z"));
        when(mapper.questionFlight(56L,true)).thenReturn(Map.of("flightStatus","ARRIVED","arrivalDelayMinutes",127,
            "occurredAt","2026-01-01T01:00:00Z"));
        var req = controller.questionData(new PolicyInput.Question("这班能赔吗",null,"12",null));
        assertEquals("1.0",req.path("termsVersion").asText());
        assertEquals(127,req.at("/context/arrivalDelayMinutes").asInt());
        assertTrue(req.at("/context/coveredEvent").asBoolean());
        assertFalse(req.toString().matches(".*(passengerId|policyId|reserveId|flightId|wallet).*"));
        verify(mapper,never()).questionProduct(anyLong());
        assertThrows(RuntimeException.class,()->controller.questionData(
            new PolicyInput.Question("这班能赔吗",null,"12","99")));
        verify(mapper,never()).questionFlight(eq(99L),anyBoolean());
    }

    @Test void missingEventAndEndOfCoverageCannotTriggerTrial() {
        var policy = Map.<String,Object>of("status","EXPIRED","effectiveAt","2026-01-01T01:00:00Z",
            "expiresAt","2026-01-03T01:00:00Z");
        assertFalse(PolicyInquiry.covered(policy,null));
        assertFalse(PolicyInquiry.covered(policy,"2026-01-03T01:00:00Z"));
        assertTrue(PolicyInquiry.covered(policy,"2026-01-03T00:59:59Z"));
        assertFalse(PolicyInquiry.covered(Map.of("status","CANCELLED"),"2026-01-02T00:00:00Z"));
    }

    @Test void quoteUsesCurrentProductAndFlightWithoutLoadingAPassenger() {
        when(mapper.questionProduct(2L)).thenReturn(Map.of("productCode","STD","termsVersion","2.0","status","ACTIVE"));
        when(mapper.questionFlight(56L,false)).thenReturn(Map.of("flightStatus","SCHEDULED","timeZone","America/New_York",
            "departureLocal","2026-12-30T09:00:00"));
        var data=controller.questionData(new PolicyInput.Question("最晚什么时候能投保","2",null,"56"));
        assertEquals("2026-12-30T14:00:00Z",data.at("/context/departureUtc").asText());
        assertEquals("2.0",data.path("termsVersion").asText());
        verifyNoInteractions(service);
    }
}
