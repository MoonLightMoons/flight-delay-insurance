package com.flightdelayinsurance.module.ai;

import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.system.Actor;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ChatControllerTest {
    @Test void historyOmitsMutableClaimFacts() {
        var result=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                .put("source","CLAIM").put("answer","已赔付 200 元");
        var summary=ChatController.memorySummary(result);
        org.junit.jupiter.api.Assertions.assertFalse(summary.contains("200"));
        org.junit.jupiter.api.Assertions.assertFalse(summary.contains("已赔付"));
        org.junit.jupiter.api.Assertions.assertTrue(summary.contains("claim_record"));
    }

    @Test void bindsConversationToActorAndPolicy() {
        var controller = new ChatController(null,null,null);
        var actor = new Actor("1",Actor.PASSENGER,"1","1");
        var scope = new ChatController.Scope(actor,"policy",null,"1",null);
        String id = controller.remember(scope,List.of(),"到达延误119分钟赔吗");
        var turns = controller.recall(id,scope);
        assertEquals(List.of("到达延误119分钟赔吗"),turns);
        var other = new Actor("2",Actor.PASSENGER,"2","2");
        assertThrows(BusinessException.class,()->controller.recall(id,new ChatController.Scope(other,"policy",null,"1",null)));
        assertThrows(BusinessException.class,()->controller.recall(id,new ChatController.Scope(actor,"policy",null,"2",null)));
    }
}
