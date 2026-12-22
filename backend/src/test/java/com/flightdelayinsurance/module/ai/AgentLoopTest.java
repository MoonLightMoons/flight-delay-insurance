package com.flightdelayinsurance.module.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AgentLoopTest {
    @Test
    void followsResultsAcrossCallsAndStopsOnDuplicate() {
        var json = new ObjectMapper();
        var history = new ArrayList<ObjectNode>();
        var count = new AtomicInteger();
        var answer = AgentLoop.run(history, 0, messages -> {
            int n = messages.size() / 2;
            if (n > 0) assertEquals("result" + n, messages.getLast().path("content").asText());
            var response = json.createObjectNode();
            response.putArray("choices").addObject().putObject("message").putArray("tool_calls")
                    .addObject().put("id", "call" + n).putObject("function")
                    .put("name", "lookup").put("arguments", String.valueOf(Math.min(n, 5)));
            return response;
        }, call -> "result" + count.incrementAndGet());
        assertNull(answer);
        assertEquals(6, count.get());
        assertEquals("call6", history.getLast().path("tool_call_id").asText());
        assertEquals("result6", history.getLast().path("content").asText());
    }
}
