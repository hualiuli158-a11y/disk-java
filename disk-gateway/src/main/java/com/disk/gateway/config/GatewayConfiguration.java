package com.disk.gateway.config;

import com.disk.common.auth.JwtService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

import java.time.Duration;

@Configuration
public class GatewayConfiguration {

    @Bean
    public JwtService jwtService(
            @Value("${disk.jwt.secret:0123456789abcdef0123456789abcdef}") String secret,
            @Value("${disk.jwt.issuer:disk}") String issuer,
            @Value("${disk.jwt.expire:24h}") Duration expire) {
        return new JwtService(secret, issuer, expire);
    }

    /**
     * 网关限流维度解析器：已认证请求优先按 X-User-Id 限流，未认证请求按客户端 IP 限流。
     */
    @Bean
    public KeyResolver userOrIpKeyResolver() {
        return exchange -> {
            String userId = exchange.getRequest().getHeaders().getFirst("X-User-Id");
            if (userId != null && !userId.isBlank()) {
                return Mono.just("user:" + userId);
            }
            String forwarded = exchange.getRequest().getHeaders().getFirst("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return Mono.just("ip:" + forwarded.split(",")[0].trim());
            }
            var remote = exchange.getRequest().getRemoteAddress();
            String host = (remote != null && remote.getAddress() != null)
                    ? remote.getAddress().getHostAddress()
                    : "unknown";
            return Mono.just("ip:" + host);
        };
    }
}
