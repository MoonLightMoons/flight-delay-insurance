package com.flightdelayinsurance.module.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.mapper.PolicyMapper;
import com.flightdelayinsurance.module.policy.service.PolicyInquiry;
import com.flightdelayinsurance.module.policy.service.PolicyService;
import com.flightdelayinsurance.module.system.Actor;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BusinessInquiryTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PolicyMapper mapper = mock(PolicyMapper.class);
    private final PolicyService policies = mock(PolicyService.class);

    @Test void quotationRequiresConfirmedActiveProduct() {
        var q = new PolicyInput.Question("什么时候截止投保","2",null,null);
        for (String status : new String[]{"DRAFT","INACTIVE",""}) {
            when(mapper.questionProduct(2L)).thenReturn(status.isEmpty() ? Map.of() : Map.of("status",status));
            var e = assertThrows(BusinessException.class, () -> PolicyInquiry.buildQuestion(json,mapper,policies,42L,q));
            assertEquals(HttpStatus.NOT_FOUND,e.getStatus());
        }
        verifyNoInteractions(policies);
    }

    @Test void enforceSessionOwnershipBeforeQuestionLeavesProcess() {
        var controller = new BusinessPolicies(mapper,policies,null,json);
        var q = new PolicyInput.Question("延误能赔吗",null,"12",null);
        var admin = new Actor("3",Actor.ADMIN,null,null);
        var passenger = new Actor("6",Actor.PASSENGER,"42","8");
        assertEquals(HttpStatus.FORBIDDEN,assertThrows(BusinessException.class,() -> controller.ask(admin,q)).getStatus());
        verifyNoInteractions(policies);
        when(policies.detail(42L,12L)).thenThrow(new BusinessException(HttpStatus.NOT_FOUND,"保单不存在"));
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(BusinessException.class,() -> controller.ask(passenger,q)).getStatus());
        verify(policies).detail(42L,12L);
        verifyNoInteractions(mapper);
    }
}
