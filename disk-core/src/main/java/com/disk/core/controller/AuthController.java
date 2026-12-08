package com.disk.core.controller;

import com.disk.common.auth.UserContext;
import com.disk.core.entity.UserEntity;
import com.disk.core.service.AccountService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequiredArgsConstructor
public class AuthController {

    private final AccountService accountService;

    public record CredentialsRequest(
            @NotBlank @Size(min = 3, max = 64) String username,
            @NotBlank @Size(min = 6, max = 128) String password
    ) {}

    @PostMapping("/register")
    public Map<String, Object> register(@Valid @RequestBody CredentialsRequest req) {
        AccountService.AuthResult res = accountService.register(req.username().trim(), req.password());
        return Map.of(
                "user_id", res.userId(),
                "username", res.username(),
                "access_token", res.accessToken()
        );
    }

    @PostMapping("/login")
    public Map<String, Object> login(@Valid @RequestBody CredentialsRequest req) {
        AccountService.AuthResult res = accountService.login(req.username().trim(), req.password());
        return Map.of(
                "user_id", res.userId(),
                "username", res.username(),
                "access_token", res.accessToken()
        );
    }

    @GetMapping("/api/profile")
    public Map<String, Object> profile() {
        UserEntity user = accountService.getUserById(UserContext.requireUserId());
        return Map.of(
                "id", user.getId(),
                "username", user.getUsername(),
                "create_time", user.getCreateTime()
        );
    }

    @GetMapping("/api/quota")
    public Map<String, Object> quota() {
        UserEntity user = accountService.getUserById(UserContext.requireUserId());
        long remaining = Math.max(0L, user.getQuotaLimit() - user.getUsedQuota());
        return Map.of(
                "used_quota", user.getUsedQuota(),
                "quota_limit", user.getQuotaLimit(),
                "remaining_quota", remaining
        );
    }
}
