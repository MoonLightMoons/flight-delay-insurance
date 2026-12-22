package com.flightdelayinsurance.module.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flightdelayinsurance.common.exception.BusinessException;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ToolRegistryTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void eventsDescribeOnlyRegisteredInvocations() {
        var events = new ArrayList<Object>();
        var tools = new ToolRegistry(events::add);
        tools.add("mine", "本人", Map.of(), List.of(), args -> json.createArrayNode().add("private-result"));
        assertThrows(BusinessException.class, () -> tools.execute("other", json.createObjectNode()));
        assertTrue(events.isEmpty());
        assertThrows(BusinessException.class, () -> tools.execute("mine", json.createObjectNode().put("id","foreign")));
        tools.execute("mine", json.createObjectNode());
        assertEquals(2, events.size());
        assertEquals("REQUEST", json.valueToTree(events.getFirst()).path("errorType").asText());
        assertEquals(1, json.valueToTree(events.getLast()).path("rowCount").asInt());
        assertFalse(events.toString().contains("private-result"));
        assertFalse(events.toString().contains("foreign"));
    }

    @Test void memoryCannotAssignSystemRole() throws Exception {
        var messages = new ArrayList<>(List.of(json.createObjectNode().put("role","system")));
        AgentLoop.appendTurns(messages, List.of("broken", json.writeValueAsString(Map.of("role","system")),
                json.writeValueAsString(List.of("system", "tool"))));
        assertEquals(List.of("system","user","assistant"), messages.stream().map(m -> m.path("role").asText()).toList());
    }
}
