package com.flightdelayinsurance.module.policy.demo;

import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.policy.rag.PolicyQuestionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/** 团队库只提供公共航班。此配置不注册演示旅客、资金适配器和签发接口。 */
@Controller
@Profile("!business & policy-preview")
public class FlightPreviewController {
    private final JdbcTemplate db;

    private final ObjectMapper json;
    private final PolicyQuestionService questions;

    public FlightPreviewController(JdbcTemplate db, ObjectMapper json, PolicyQuestionService questions) {
        this.db = db;
        this.json = json;
        this.questions = questions;
    }

    private boolean questionsEnabled() {
        return Boolean.parseBoolean(System.getenv("POLICY_PREVIEW_QA"));
    }

    @GetMapping("/policies")
    public String view() { return "forward:/index.html"; }

    @GetMapping("/api/policy-demo") @ResponseBody
    public ApiResponse<?> preview() {
        return ApiResponse.success(Map.of("readOnly", true, "questionsEnabled", questionsEnabled(),
                "flights", PolicyFlights.available(db)));
    }

    public record PreviewQuestion(String question, String flightId) {}

    @PostMapping("/api/policy-questions") @ResponseBody
    public ApiResponse<?> ask(@RequestBody PreviewQuestion q) {
        if (!questionsEnabled()) throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"条款服务未配置");
        if (q.question()==null || q.question().isBlank() || q.question().length()>160 || q.flightId()==null)
            throw new BusinessException(HttpStatus.BAD_REQUEST,"请输入航班和问题");
        var flight=PolicyFlights.available(db).stream()
                .filter(f->q.flightId().equals(f.get("flightId"))).findFirst()
                .orElseThrow(()->new BusinessException(HttpStatus.NOT_FOUND,"请选择计划中的模拟航班"));
        var data=json.createObjectNode().put("preview",true).put("question",q.question());
        data.putObject("context").put("source","PREVIEW").put("flightStatus","SCHEDULED")
                .put("departureUtc",(String)flight.get("scheduledDepartureUtc"));
        return ApiResponse.success(questions.ask(data));
    }
}
