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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 秒传持有性挑战证明（Proof-of-Possession, PoP）服务：
 * 1. 防越权读取：服务端随机选取字节区间并生成 128-bit 随机 nonce，签发 60s 一次性 challenge token；
 * 2. 防读取放大攻击：由于底层 gRPC Get 流从偏移 0 顺序读取，将挑战抽样窗口严格限制在文件前 1 MiB 内（跳过前 64B 固定文件魔数头），
 *    使单次校验的内部最大流式读取开销恒定 <= 1 MiB，同时叠加单用户每分钟最多 30 次的独立秒传探测限流。
 */
@Slf4j
@Component
public class InstantUploadChallengeService {

    public static final long MAX_CHALLENGE_PREFIX_BYTES = 1024L * 1024L; // 1 MiB 上限，阻断深偏移流式空读放大
    public static final int MAX_PROBES_PER_MINUTE = 30;

    private static final String REDIS_KEY_PREFIX = "disk:instant:pop:";
    private static final String RATE_LIMIT_KEY_PREFIX = "disk:instant:ratelimit:";
    private static final Duration CHALLENGE_TTL = Duration.ofSeconds(60);
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofSeconds(60);
    private static final int MIN_SLICE_BYTES = 1024;
    private static final int MAX_SLICE_BYTES = 4096;
    private static final long MAGIC_HEADER_SKIP_BYTES = 64L;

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
    private final Cache<Long, AtomicInteger> localRateLimitFallback = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(RATE_LIMIT_WINDOW)
            .build();

    public InstantUploadChallengeService(StringRedisTemplate redisTemplate,
                                         ObjectStorageClient storageClient,
                                         ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.storageClient = storageClient;
        this.objectMapper = objectMapper;
    }

    /**
     * 针对秒传接口的独立每用户限流（默认 30 次/分钟），防止恶意高频刷挑战放大底层存储读流量。
     */
    public void assertInstantProbeRateLimit(long userId) {
        String key = RATE_LIMIT_KEY_PREFIX + userId;
        try {
            var ops = redisTemplate.opsForValue();
            Long count = ops.increment(key);
            if (count != null && count == 1L) {
                redisTemplate.expire(key, RATE_LIMIT_WINDOW);
            }
            if (count != null && count > MAX_PROBES_PER_MINUTE) {
                throw new BizException(ErrorCode.TOO_MANY_REQUESTS, "秒传探测过于频繁，请稍后再试");
            }
            return;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.debug("Redis unavailable for instant upload rate limit, using local fallback: {}", e.getMessage());
        }

        AtomicInteger counter = localRateLimitFallback.get(userId, k -> new AtomicInteger(0));
        if (counter.incrementAndGet() > MAX_PROBES_PER_MINUTE) {
            throw new BizException(ErrorCode.TOO_MANY_REQUESTS, "秒传探测过于频繁，请稍后再试");
        }
    }

    public ChallengeView issueChallenge(long userId, String sha256, long fileSize) {
        long searchableSpan = Math.min(fileSize, MAX_CHALLENGE_PREFIX_BYTES);
        int sliceLen;
        long offset;
        if (searchableSpan <= 0) {
            sliceLen = 0;
            offset = 0L;
        } else if (searchableSpan <= MAX_SLICE_BYTES) {
            sliceLen = (int) searchableSpan;
            offset = 0L;
        } else {
            int maxWindow = (int) Math.min(MAX_SLICE_BYTES, searchableSpan);
            sliceLen = MIN_SLICE_BYTES + secureRandom.nextInt(maxWindow - MIN_SLICE_BYTES + 1);
            long maxOffset = searchableSpan - sliceLen;
            long minOffset = Math.min(MAGIC_HEADER_SKIP_BYTES, maxOffset);
            offset = minOffset + nextRandomOffset(maxOffset - minOffset);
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
