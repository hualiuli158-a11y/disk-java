package com.disk.core.controller;

import com.disk.common.auth.UserContext;
import com.disk.core.entity.UserEntity;
import com.disk.core.service.AccountService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@Tag(name = "1. 账号与认证", description = "用户注册、登录及个人信息与配额查询")
@RestController
@RequiredArgsConstructor
public class AuthController {

    private final AccountService accountService;

    public record CredentialsRequest(
            @NotBlank(message = "用户名不能为空")
            @Size(min = 2, max = 64, message = "用户名长度需在 2 到 64 个字符之间")
            String username,
            @NotBlank(message = "密码不能为空")
            @Size(min = 6, max = 128, message = "密码长度至少需要 6 个字符")
            String password
    ) {}

    @Operation(summary = "用户注册", description = "注册新账号并初始化个人根目录，返回 JWT access_token")
    @SecurityRequirements
    @PostMapping("/register")
    public Map<String, Object> register(@Valid @RequestBody CredentialsRequest req) {
        AccountService.AuthResult res = accountService.register(req.username().trim(), req.password());
        return Map.of(
                "user_id", res.userId(),
                "username", res.username(),
                "access_token", res.accessToken()
        );
    }

    @Operation(summary = "用户登录", description = "校验用户名密码并返回 JWT access_token（连续失败过多会触发临时锁定）")
    @SecurityRequirements
    @PostMapping("/login")
    public Map<String, Object> login(@Valid @RequestBody CredentialsRequest req) {
        AccountService.AuthResult res = accountService.login(req.username().trim(), req.password());
        return Map.of(
                "user_id", res.userId(),
                "username", res.username(),
                "access_token", res.accessToken()
        );
    }

    @Operation(summary = "查询当前用户信息")
    @GetMapping("/api/profile")
    public Map<String, Object> profile() {
        UserEntity user = accountService.getUserById(UserContext.requireUserId());
        return Map.of(
                "id", user.getId(),
                "username", user.getUsername(),
                "used_quota", user.getUsedQuota(),
                "quota_limit", user.getQuotaLimit(),
                "create_time", user.getCreateTime()
        );
    }

    @Operation(summary = "查询当前用户存储配额")
    @GetMapping("/api/quota")
    public Map<String, Object> quota() {
        UserEntity user = accountService.getUserById(UserContext.requireUserId());
        long remaining = Math.max(0L, user.getQuotaLimit() - user.getUsedQuota());
        return Map.of(
                "used", user.getUsedQuota(),
                "limit", user.getQuotaLimit(),
                "remaining", remaining
        );
    }
}
