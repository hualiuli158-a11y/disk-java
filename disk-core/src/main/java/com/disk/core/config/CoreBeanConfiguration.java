package com.disk.core.config;

import com.disk.common.auth.JwtService;
import com.disk.common.concurrency.RedisDistributedLock;
import com.disk.common.concurrency.RedisLoginAttemptGuard;
import com.disk.common.concurrency.RedisQuotaGuard;
import com.disk.common.concurrency.RedisUploadConcurrencyGuard;
import com.disk.core.cache.FileMetadataCache;
import com.disk.storage.GrpcObjectStorageClient;
import com.disk.storage.LocalObjectStorageClient;
import com.disk.storage.ObjectStorageClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

@Slf4j
@Configuration
public class CoreBeanConfiguration {

    @Bean
    public JwtService jwtService(DiskProperties properties) {
        DiskProperties.Jwt jwt = properties.getJwt();
        return new JwtService(jwt.getSecret(), jwt.getIssuer(), jwt.getExpire());
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean(destroyMethod = "close")
    public ObjectStorageClient objectStorageClient(DiskProperties properties) throws IOException {
        DiskProperties.Storage s = properties.getStorage();
        if ("grpc".equalsIgnoreCase(s.getType())) {
            return new GrpcObjectStorageClient(
                    s.getGrpcHost(),
                    s.getGrpcPort(),
                    s.isGrpcTlsEnabled(),
                    s.getGrpcCaCertPath(),
                    s.getGrpcClientCertPath(),
                    s.getGrpcClientKeyPath(),
                    s.getGrpcTimeoutSeconds()
            );
        }
        return new LocalObjectStorageClient(Path.of(s.getLocalRoot()));
    }

    @Bean
    public RedisUploadConcurrencyGuard redisUploadConcurrencyGuard(
            StringRedisTemplate redisTemplate,
            DiskProperties properties) {
        DiskProperties.Upload u = properties.getUpload();
        return new RedisUploadConcurrencyGuard(
                redisTemplate,
                u.getConcurrentPerUser(),
                u.getConcurrentGlobal(),
                300L
        );
    }

    @Bean
    public RedisQuotaGuard redisQuotaGuard(StringRedisTemplate redisTemplate) {
        return new RedisQuotaGuard(redisTemplate);
    }

    @Bean
    public RedisDistributedLock redisDistributedLock(StringRedisTemplate redisTemplate) {
        return new RedisDistributedLock(redisTemplate);
    }

    @Bean
    public RedisLoginAttemptGuard redisLoginAttemptGuard(StringRedisTemplate redisTemplate) {
        return new RedisLoginAttemptGuard(redisTemplate, 5, Duration.ofMinutes(15));
    }

    /**
     * 订阅文件元数据失效广播频道，确保多实例部署时各节点 L1 Caffeine 本地缓存同步失效。
     */
    @Bean
    public RedisMessageListenerContainer cacheEvictListenerContainer(
            RedisConnectionFactory connectionFactory,
            FileMetadataCache fileMetadataCache) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener((message, pattern) -> {
            String payload = new String(message.getBody(), StandardCharsets.UTF_8);
            try {
                long fileId = Long.parseLong(payload.trim());
                fileMetadataCache.invalidateLocal(fileId);
            } catch (NumberFormatException ex) {
                log.warn("Ignored malformed file metadata evict message: {}", payload);
            }
        }, new ChannelTopic(FileMetadataCache.EVICT_CHANNEL));
        return container;
    }
}
