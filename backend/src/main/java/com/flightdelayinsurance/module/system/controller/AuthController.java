package com.flightdelayinsurance.module.system.controller;

import com.flightdelayinsurance.common.api.ApiResponse;
import com.flightdelayinsurance.module.system.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
@Profile("business")
public class AuthController {
    private final SessionService auth;
    public AuthController(SessionService auth) { this.auth=auth; }
    public record Credentials(@NotBlank @Size(max=64) String username,@NotBlank @Size(max=128) String password) {}
    @PostMapping("/login")
    public ApiResponse<?> login(@RequestBody @Valid Credentials in) {
        return ApiResponse.success(auth.login(in.username(),in.password()));
    }
    @GetMapping("/me")
    public ApiResponse<?> me(@RequestAttribute Actor actor) { return ApiResponse.success(actor); }
    @PostMapping("/logout")
    public ApiResponse<?> logout(@RequestHeader("Authorization") String header) {
        auth.logout(header); return ApiResponse.success(null);
    }
}
