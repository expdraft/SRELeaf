package com.sreleaf.agent.controller;

import com.sreleaf.agent.common.Result;
import com.sreleaf.agent.dto.AuthTokenResponse;
import com.sreleaf.agent.dto.LoginRequest;
import com.sreleaf.agent.dto.RegisterRequest;
import com.sreleaf.agent.dto.UserProfileResponse;
import com.sreleaf.agent.security.UserContext;
import com.sreleaf.agent.services.AuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/register")
    public Result<AuthTokenResponse> register(@RequestBody RegisterRequest request) {
        return Result.ok(authService.register(request));
    }

    @PostMapping("/login")
    public Result<AuthTokenResponse> login(@RequestBody LoginRequest request) {
        return Result.ok(authService.login(request));
    }

    @GetMapping("/me")
    public Result<UserProfileResponse> me() {
        Long userId = UserContext.requireUserId();
        return Result.ok(authService.getCurrentUser(userId));
    }
}
