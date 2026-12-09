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
     * 网关限流维度解析器：
     * 1. 已认证请求（经 JwtAuthGlobalFilter 验签覆盖后）优先按 X-User-Id 限流；
     * 2. 未认证请求优先读取反向代理覆盖写入的 X-Real-IP，或取 X-Forwarded-For 最右侧一跳（由可信 Nginx 追加），
     *    防止客户端伪造 X-Forwarded-For 首段绕过登录/注册限流。
     */
    @Bean
    public KeyResolver userOrIpKeyResolver() {
        return exchange -> {
            String userId = exchange.getRequest().getHeaders().getFirst("X-User-Id");
            if (userId != null && !userId.isBlank()) {
                return Mono.just("user:" + userId);
            }
            return Mono.just("ip:" + resolveClientIp(exchange.getRequest()));
        };
    }

    public static String resolveClientIp(org.springframework.http.server.reactive.ServerHttpRequest request) {
        String realIp = request.getHeaders().getFirst("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        String forwarded = request.getHeaders().getFirst("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            String[] hops = forwarded.split(",");
            for (int i = hops.length - 1; i >= 0; i--) {
                String candidate = hops[i].trim();
                if (!candidate.isEmpty()) {
                    return candidate;
                }
            }
        }
        var remote = request.getRemoteAddress();
        return (remote != null && remote.getAddress() != null)
                ? remote.getAddress().getHostAddress()
                : "unknown";
    }
}
