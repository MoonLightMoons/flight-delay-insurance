package com.flightdelayinsurance.module.system.controller;

import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.module.system.Actor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import static com.flightdelayinsurance.common.Inputs.forbidden;

@RestController
@Profile("business")
public class IsolationCheck {
    private final JdbcTemplate db;
    private final String expected;
    public IsolationCheck(JdbcTemplate db,@Value("${backend.test-database:}") String expected) {
        this.db=db;this.expected=expected;
    }
    @GetMapping("/api/internal/test-context")
    public ApiResponse<?> check(@RequestAttribute Actor actor) {
        actor.allow(Actor.ADMIN);
        if (expected.isBlank() || !expected.equals(db.queryForObject("SELECT DATABASE()",String.class))
                || db.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.tables
                    WHERE table_schema=DATABASE() AND table_name='backend_isolated_marker'
                    """,Long.class)!=1
                || db.queryForObject("SELECT COUNT(*) FROM backend_isolated_marker WHERE purpose='business-api-tests'",Long.class)!=1)
            throw forbidden();
        return ApiResponse.success(Map.of("isolated",true));
    }
}
