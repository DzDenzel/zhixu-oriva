package com.oriva.account.controller;

import com.oriva.account.dto.AuthResponse;
import com.oriva.account.dto.DeviceRegisterRequest;
import com.oriva.account.dto.LoginChallengeRequest;
import com.oriva.account.dto.LoginChallengeResponse;
import com.oriva.account.dto.LoginRequest;
import com.oriva.account.dto.MergeRequest;
import com.oriva.account.dto.RegisterRequest;
import com.oriva.account.dto.SendCodeRequest;
import com.oriva.account.service.AuthService;
import com.oriva.account.service.LoginChallengeService;
import com.oriva.common.ApiResponse;
import com.oriva.common.auth.RequireActiveDevice;
import com.oriva.common.auth.UserContext;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 认证与账号接口（对应 04-技术实现/接口设计.md 2.1 + v2.8 登录挑战）。
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;
    private final LoginChallengeService loginChallengeService;

    @Autowired
    public AuthController(AuthService authService,
                          @Autowired(required = false) LoginChallengeService loginChallengeService) {
        this.authService = authService;
        this.loginChallengeService = loginChallengeService;
    }

    public AuthController(AuthService authService) {
        this(authService, null);
    }

    @PostMapping("/device")
    public ApiResponse<AuthResponse> deviceRegister(@Valid @RequestBody DeviceRegisterRequest req) {
        return ApiResponse.ok(authService.deviceRegister(req));
    }

    @PostMapping("/code/send")
    public ApiResponse<Void> sendCode(@Valid @RequestBody SendCodeRequest req) {
        authService.sendCode(req);
        return ApiResponse.ok();
    }

    @PostMapping("/register")
    public ApiResponse<AuthResponse> register(@Valid @RequestBody RegisterRequest req) {
        return ApiResponse.ok(authService.register(req));
    }

    @PostMapping("/login/challenge")
    public ApiResponse<LoginChallengeResponse> loginChallenge(@Valid @RequestBody LoginChallengeRequest req) {
        LoginChallengeService service = loginChallengeService != null
                ? loginChallengeService
                : new LoginChallengeService();
        return ApiResponse.ok(service.issue(req.getDeviceUid()));
    }

    @PostMapping("/login")
    public ApiResponse<AuthResponse> login(@Valid @RequestBody LoginRequest req) {
        return ApiResponse.ok(authService.login(req));
    }

    @RequireActiveDevice
    @PostMapping("/merge")
    public ApiResponse<Map<String, Long>> merge(@Valid @RequestBody MergeRequest req) {
        return ApiResponse.ok(authService.merge(UserContext.userId(), req.getGuestUserId(), req.getGuestToken()));
    }
}
