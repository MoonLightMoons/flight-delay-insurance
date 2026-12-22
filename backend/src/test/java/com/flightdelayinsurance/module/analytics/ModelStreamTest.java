package com.flightdelayinsurance.module.analytics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flightdelayinsurance.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import com.flightdelayinsurance.module.ai.ModelStream;
import static org.junit.jupiter.api.Assertions.*;

class ModelStreamTest {
    private final ObjectMapper json = new ObjectMapper();
    private final List<Object> events = new ArrayList<>();
    private final ModelStream stream = new ModelStream(json, events::add);

    @Test void onlyPublishesMarkdownAndSkipsReasoning() throws Exception {
        StringBuilder input = new StringBuilder();
        for (var text : List.of("**第一行**", "\n下一行")) {
            var root = json.createObjectNode();
            root.putArray("choices").addObject().putObject("delta").put("content",text).put("reasoning_content","internal");
            input.append("data: ").append(root).append("\n\n");
        }
        input.append("data: [DONE]\n");
        stream.read(new ByteArrayInputStream(input.toString().getBytes(StandardCharsets.UTF_8)));
        assertEquals(List.of(Map.of("delta","**第一行**"),Map.of("delta","\n下一行")),events);
    }

    @Test void acceptsFurtherToolCalls() throws Exception {
        var input = """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"x","arguments":"{"}}]}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]}}]}
            data: [DONE]
            """;
        var reply=stream.read(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)));
        assertEquals("{}",reply.at("/choices/0/message/tool_calls/0/function/arguments").asText());
        assertTrue(events.isEmpty());
        assertThrows(EOFException.class,()->stream.read(InputStream.nullInputStream()));
    }

    @Test void flightPlanBindsDatesAndRequiresCarrierGrain() {
        String sql = "SELECT bts_carrier_code, MAX(cancelled) FROM v_analytics_rollup "
            + "WHERE flight_date >= '2025-12-01' AND flight_date < '2026-01-01' GROUP BY bts_carrier_code";
        var query = AnalystSql.parse(json.createObjectNode().put("sql",sql));
        assertTrue(query.plan().sql().contains("grain='C'"));
        assertEquals("2025-12-01",query.plan().params().getFirst());
        for (String invalid : List.of(sql+";",sql.replace("cancelled","other"),sql.replace("2025","2022")))
            assertThrows(BusinessException.class,()->AnalystSql.parse(json.createObjectNode().put("sql",invalid)));
    }
}
