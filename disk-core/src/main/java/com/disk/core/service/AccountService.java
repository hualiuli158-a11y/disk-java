package com.disk.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.disk.common.auth.JwtService;
import com.disk.common.concurrency.RedisLoginAttemptGuard;
import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.entity.FolderEntity;
import com.disk.core.entity.UserEntity;
import com.disk.core.mapper.FolderMapper;
import com.disk.core.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class AccountService {

    private static final long DEFAULT_QUOTA_LIMIT = 10L * 1024 * 1024 * 1024; // 10 GiB

    private final UserMapper userMapper;
    private final FolderMapper folderMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final RedisLoginAttemptGuard loginAttemptGuard;

    public record AuthResult(long userId, String username, String accessToken) {}

    @Transactional(rollbackFor = Exception.class)
    public AuthResult register(String username, String rawPassword) {
        if (username == null || username.trim().length() < 2 || username.trim().length() > 64) {
            throw new BizException(ErrorCode.BAD_REQUEST, "用户名长度需在 2 到 64 个字符之间");
        }
        if (rawPassword == null || rawPassword.trim().isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "密码不能只包含空白字符");
        }
        if (rawPassword.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw new BizException(ErrorCode.BAD_REQUEST, "密码长度不能超过 72 字节");
        }
        Long existing = userMapper.selectCount(new LambdaQueryWrapper<UserEntity>()
                .eq(UserEntity::getUsername, username));
        if (existing != null && existing > 0) {
            throw new BizException(ErrorCode.CONFLICT, "用户名已存在");
        }

        LocalDateTime now = LocalDateTime.now();
        UserEntity user = new UserEntity();
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(rawPassword));
        user.setCreateTime(now);
        user.setUsedQuota(0L);
        user.setQuotaLimit(DEFAULT_QUOTA_LIMIT);
        userMapper.insert(user);

        // 在同一事务内初始化用户根目录
        FolderEntity root = new FolderEntity();
        root.setUserId(user.getId());
        root.setParentId(null);
        root.setName("root");
        root.setDeletionKey("");
        root.setCreatedAt(now);
        root.setUpdatedAt(now);
        folderMapper.insert(root);

        String token = jwtService.generateToken(user.getId(), user.getUsername());
        return new AuthResult(user.getId(), user.getUsername(), token);
    }

    public AuthResult login(String username, String rawPassword) {
        loginAttemptGuard.assertNotLocked(username);
        UserEntity user = userMapper.selectOne(new LambdaQueryWrapper<UserEntity>()
                .eq(UserEntity::getUsername, username));
        if (user == null || !passwordEncoder.matches(rawPassword, user.getPassword())) {
            loginAttemptGuard.recordFailure(username);
            throw new BizException(ErrorCode.UNAUTHORIZED, "用户名或密码错误");
        }
        loginAttemptGuard.clearFailures(username);
        String token = jwtService.generateToken(user.getId(), user.getUsername());
        return new AuthResult(user.getId(), user.getUsername(), token);
    }

    public UserEntity getUserById(long userId) {
        UserEntity user = userMapper.selectById(userId);
        if (user == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "用户不存在");
        }
        return user;
    }
}
