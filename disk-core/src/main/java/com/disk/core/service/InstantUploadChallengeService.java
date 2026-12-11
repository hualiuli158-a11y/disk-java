package com.disk.core.service;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.storage.ObjectStorageClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

/**
 * 秒传持有性挑战证明（Proof-of-Possession, PoP）服务：
 * 防止攻击者仅凭已知/泄露的 SHA-256 摘要越权挂载读取他人文件内容。
 * 流程：
 * 1. 服务端随机选取物理文件内一段 [offset, offset + length) 字节区间并生成 128-bit 随机 nonce，签发 60s 一次性 challenge token；
 * 2. 客户端读取本地文件对应切片，计算 SHA-256(UTF8(nonce) || file[offset : offset + length]) 提交；
 * 3. 服务端原子消费（一次性防重放）challenge token，按区间读取底层存储块做常量时间比对，通过才允许秒传建档。
 */
@Slf4j
@Component
public class InstantUploadChallengeService {

    private static final String REDIS_KEY_PREFIX = "disk:instant:pop:";
    private static final Duration CHALLENGE_TTL = Duration.ofSeconds(60);
    private static final int MIN_SLICE_BYTES = 1024;
    private static final int MAX_SLICE_BYTES = 4096;

    public record ChallengeView(
            String token,
            long offset,
            int length,
            String nonce
    ) {}

    public record StoredChallenge(
            long userId,
            String sha256,
            long offset,
            int length,
            String nonce
    ) {}

    private final StringRedisTemplate redisTemplate;
    private final ObjectStorageClient storageClient;
    private final ObjectMapper objectMapper;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Cache<String, StoredChallenge> localFallbackCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(CHALLENGE_TTL)
            .build();

    public InstantUploadChallengeService(StringRedisTemplate redisTemplate,
                                         ObjectStorageClient storageClient,
                                         ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.storageClient = storageClient;
        this.objectMapper = objectMapper;
    }

    public ChallengeView issueChallenge(long userId, String sha256, long fileSize) {
        int sliceLen;
        long offset;
        if (fileSize <= 0) {
            sliceLen = 0;
            offset = 0L;
        } else if (fileSize <= MAX_SLICE_BYTES) {
            sliceLen = (int) fileSize;
            offset = 0L;
        } else {
            int maxWindow = (int) Math.min(MAX_SLICE_BYTES, fileSize);
            sliceLen = MIN_SLICE_BYTES + secureRandom.nextInt(maxWindow - MIN_SLICE_BYTES + 1);
            long maxOffset = fileSize - sliceLen;
            offset = nextRandomOffset(maxOffset);
        }

        byte[] nonceBytes = new byte[16];
        secureRandom.nextBytes(nonceBytes);
        String nonce = HexFormat.of().formatHex(nonceBytes);
        String token = UUID.randomUUID().toString().replace("-", "");

        StoredChallenge stored = new StoredChallenge(userId, sha256.toLowerCase(), offset, sliceLen, nonce);
        boolean persistedInRedis = false;
        try {
            String json = objectMapper.writeValueAsString(stored);
            redisTemplate.opsForValue().set(REDIS_KEY_PREFIX + token, json, CHALLENGE_TTL);
            persistedInRedis = true;
        } catch (Exception e) {
            log.warn("Redis unavailable when issuing instant upload PoP challenge, using local fallback: {}", e.getMessage());
        }
        if (!persistedInRedis) {
            localFallbackCache.put(token, stored);
        }

        return new ChallengeView(token, offset, sliceLen, nonce);
    }

    public void verifyChallengeProof(long userId, String sha256, String storageKey,
                                     String challengeToken, String clientProofHex) {
        if (challengeToken == null || challengeToken.isBlank()
                || clientProofHex == null || !clientProofHex.trim().matches("^[0-9a-fA-F]{64}$")) {
            throw new BizException(ErrorCode.FORBIDDEN, "秒传持有性证明缺失或格式非法");
        }

        StoredChallenge challenge = consumeChallengeAtomically(challengeToken.trim());
        if (challenge == null) {
            throw new BizException(ErrorCode.FORBIDDEN, "秒传持有性挑战已过期或已被使用，请重新上传");
        }
        if (challenge.userId() != userId || !challenge.sha256().equalsIgnoreCase(sha256)) {
            throw new BizException(ErrorCode.FORBIDDEN, "秒传持有性挑战上下文不匹配");
        }

        byte[] actualSlice;
        try {
            actualSlice = challenge.length() == 0
                    ? new byte[0]
                    : storageClient.getRange(storageKey, challenge.offset(), challenge.length());
        } catch (IOException e) {
            throw new BizException(ErrorCode.STORAGE_ERROR, "校验物理分片失败: " + e.getMessage());
        }
        if (actualSlice.length != challenge.length()) {
            throw new BizException(ErrorCode.FORBIDDEN, "物理对象分片长度不一致，拒绝秒传");
        }

        byte[] expectedDigest = computeProofDigest(challenge.nonce(), actualSlice);
        byte[] providedDigest = HexFormat.of().parseHex(clientProofHex.trim().toLowerCase());
        if (!MessageDigest.isEqual(expectedDigest, providedDigest)) {
            throw new BizException(ErrorCode.FORBIDDEN, "文件持有性证明校验未通过");
        }
    }

    public static String computeProofHex(String nonce, byte[] sliceBytes) {
        return HexFormat.of().formatHex(computeProofDigest(nonce, sliceBytes));
    }

    private static byte[] computeProofDigest(String nonce, byte[] sliceBytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(nonce.getBytes(StandardCharsets.UTF_8));
            digest.update(sliceBytes);
            return digest.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private StoredChallenge consumeChallengeAtomically(String token) {
        StoredChallenge local = localFallbackCache.asMap().remove(token);
        String redisKey = REDIS_KEY_PREFIX + token;
        try {
            String raw = redisTemplate.opsForValue().getAndDelete(redisKey);
            if (raw != null && !raw.isBlank()) {
                return objectMapper.readValue(raw, StoredChallenge.class);
            }
        } catch (Exception e) {
            log.warn("Redis getAndDelete failed for PoP token, checking fallback: {}", e.getMessage());
        }
        return local;
    }

    private long nextRandomOffset(long maxInclusive) {
        if (maxInclusive <= 0) {
            return 0L;
        }
        long bound = maxInclusive + 1L;
        long bits;
        long val;
        do {
            bits = secureRandom.nextLong() >>> 1;
            val = bits % bound;
        } while (bits - val + (bound - 1L) < 0L);
        return val;
    }
}
