package com.flightdelayinsurance.module.ai;

import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.system.Actor;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ChatControllerTest {
    @Test void bindsConversationToActorAndPolicy() {
        var controller = new ChatController(null,null,null);
        var actor = new Actor("1",Actor.PASSENGER,"1","1");
        var scope = new ChatController.Scope(actor,"policy",null,"1",null);
        String id = controller.remember(scope,List.of(),"到达延误119分钟赔吗");
        var turns = controller.recall(id,scope);
        assertEquals("到达延误2小时赔吗",ChatController.resolve("那2小时呢？",turns));
        assertEquals("起飞延误2小时呢",ChatController.resolve("起飞延误2小时呢",turns));
        var other = new Actor("2",Actor.PASSENGER,"2","2");
        assertThrows(BusinessException.class,()->controller.recall(id,new ChatController.Scope(other,"policy",null,"1",null)));
        assertThrows(BusinessException.class,()->controller.recall(id,new ChatController.Scope(actor,"policy",null,"2",null)));
    }
}
