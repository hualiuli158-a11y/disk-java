package com.disk.gateway.filter;

import com.disk.common.auth.JwtService;
import com.disk.common.exception.BizException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 网关全局过滤器（基于 Netty/Reactor 非阻塞执行）：
 * 1. 为每个请求注入全链路追踪头 X-Request-Id
 * 2. 对 /api/** 统一执行 JWT 验签，并将 X-User-Id / X-Username 透传至下游微服务
 * 3. 未授权请求在网关层直接拦截返回 401，不消耗下游业务服务线程池
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthGlobalFilter implements GlobalFilter, Ordered {

    public static final String HEADER_REQUEST_ID = "X-Request-Id";
    public static final String HEADER_USER_ID = "X-User-Id";
    public static final String HEADER_USERNAME = "X-Username";

    private final JwtService jwtService;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getURI().getPath();

        String incomingReqId = request.getHeaders().getFirst(HEADER_REQUEST_ID);
        final String requestId = (incomingReqId == null || incomingReqId.isBlank())
                ? UUID.randomUUID().toString().replace("-", "")
                : incomingReqId;

        // 放行 CORS 预检、登录注册与健康探活路径（同时剥离外部伪造的内部身份头，防止伪造 X-User-Id 干扰限流或下游）
        if (request.getMethod() == HttpMethod.OPTIONS || !path.startsWith("/api/")) {
            ServerHttpRequest mutated = request.mutate()
                    .headers(headers -> {
                        headers.remove(HEADER_USER_ID);
                        headers.remove(HEADER_USERNAME);
                        headers.set(HEADER_REQUEST_ID, requestId);
                    })
                    .build();
            exchange.getResponse().getHeaders().set(HEADER_REQUEST_ID, requestId);
            return chain.filter(exchange.mutate().request(mutated).build());
        }

        String authHeader = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return unauthorized(exchange, requestId, "缺少 Bearer 访问令牌");
        }

        String token = authHeader.substring(7).trim();
        JwtService.TokenPrincipal principal;
        try {
            principal = jwtService.parseToken(token);
        } catch (BizException ex) {
            return unauthorized(exchange, requestId, ex.getMessage());
        }

        ServerHttpRequest mutated = request.mutate()
                .headers(headers -> {
                    headers.set(HEADER_REQUEST_ID, requestId);
                    headers.set(HEADER_USER_ID, String.valueOf(principal.userId()));
                    headers.set(HEADER_USERNAME, principal.username());
                })
                .build();
        exchange.getResponse().getHeaders().set(HEADER_REQUEST_ID, requestId);
        return chain.filter(exchange.mutate().request(mutated).build());
    }

    private Mono<Void> unauthorized(ServerWebExchange exchange, String requestId, String message) {
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().set(HEADER_REQUEST_ID, requestId);
        String escaped = escapeJsonString(message);
        byte[] body = ("{\"code\":\"UNAUTHORIZED\",\"msg\":\"" + escaped + "\",\"error\":\"" + escaped + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        DataBuffer buffer = response.bufferFactory().wrap(body);
        return response.writeWith(Mono.just(buffer));
    }

    static String escapeJsonString(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    @Override
    public int getOrder() {
        // 确保在 RequestRateLimiter 之前执行，使限流器能读取到 X-User-Id
        return -100;
    }
}
