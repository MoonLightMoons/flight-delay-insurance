package com.flightdelayinsurance.module.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.mapper.PolicyMapper;
import com.flightdelayinsurance.module.policy.rag.PolicyQuestionService;
import com.flightdelayinsurance.module.policy.service.PolicyInquiry;
import com.flightdelayinsurance.module.policy.service.PolicyService;
import com.flightdelayinsurance.module.system.Actor;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class BusinessInquiryTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PolicyMapper mapper = mock(PolicyMapper.class);
    private final PolicyService policies = mock(PolicyService.class);
    private final PolicyQuestionService questions = mock(PolicyQuestionService.class);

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
        var controller = new BusinessPolicies(mapper,policies,null,json,questions);
        var q = new PolicyInput.Question("延误能赔吗",null,"12",null);
        var admin = new Actor("3",Actor.ADMIN,null,null);
        var passenger = new Actor("6",Actor.PASSENGER,"42","8");
        assertEquals(HttpStatus.FORBIDDEN,assertThrows(BusinessException.class,() -> controller.ask(admin,q)).getStatus());
        verifyNoInteractions(policies);
        when(policies.detail(42L,12L)).thenThrow(new BusinessException(HttpStatus.NOT_FOUND,"保单不存在"));
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(BusinessException.class,() -> controller.ask(passenger,q)).getStatus());
        verify(policies).detail(42L,12L);
        verifyNoInteractions(mapper);
        verifyNoInteractions(questions);
    }

    @Test void businessQuestionsUseInProcessServiceAfterContextValidation() {
        var controller=new BusinessPolicies(mapper,policies,null,json,questions);
        var passenger=new Actor("6",Actor.PASSENGER,"42","8");
        when(mapper.questionProduct(2L)).thenReturn(Map.of("status","ACTIVE","productCode","STD"));
        var answer=json.createObjectNode().put("mode","CITED_EXTRACT");
        when(questions.ask(any())).thenReturn(answer);
        assertEquals(answer,controller.ask(passenger,new PolicyInput.Question("能赔吗","2",null,null)).data());
        verify(questions).ask(argThat(data->"STD".equals(data.path("productCode").asText())
                && "能赔吗".equals(data.path("question").asText())));
    }

    @Test void adminReadsPolicyByIdWhilePassengerRemainsScoped() {
        var controller=new BusinessPolicies(mapper,policies,null,json,questions);
        var admin=new Actor("3",Actor.ADMIN,null,null);
        var passenger=new Actor("6",Actor.PASSENGER,"42","8");
        Map<String,Object> first=Map.of("policyId","12","passengerId","21");
        Map<String,Object> second=Map.of("policyId","13","passengerId","42");
        when(policies.detailForAdmin(12L)).thenReturn(first);
        when(policies.detailForAdmin(13L)).thenReturn(second);
        assertEquals(first,controller.detail(admin,"12").data());
        assertEquals(second,controller.detail(admin,"13").data());
        verify(policies,never()).detail(anyLong(),anyLong());
        when(policies.detail(42L,12L)).thenThrow(new BusinessException(HttpStatus.NOT_FOUND,"查无此保单"));
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(BusinessException.class,()->controller.detail(passenger,"12")).getStatus());
        var operator=new Actor("4",Actor.OPS,null,null);
        assertEquals(HttpStatus.FORBIDDEN,assertThrows(BusinessException.class,()->controller.detail(operator,"12")).getStatus());
    }
}
