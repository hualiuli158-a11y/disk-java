package com.disk.gateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayConfigurationTest {

    private final KeyResolver resolver = new GatewayConfiguration().userOrIpKeyResolver();

    @Test
    void shouldIgnoreSpoofedLeftmostXForwardedForAndUseProxyAppendedRightmostIp() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/login")
                        .header("X-Forwarded-For", "1.1.1.1, 8.8.8.8, 203.0.113.42")
                        .build());

        assertThat(resolver.resolve(exchange).block()).isEqualTo("ip:203.0.113.42");
    }

    @Test
    void shouldPreferXRealIpAndUserIdWhenPresent() {
        MockServerWebExchange ipExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/login")
                        .header("X-Real-IP", "198.51.100.7")
                        .header("X-Forwarded-For", "1.1.1.1, 203.0.113.42")
                        .remoteAddress(new InetSocketAddress("127.0.0.1", 54321))
                        .build());
        assertThat(resolver.resolve(ipExchange).block()).isEqualTo("ip:198.51.100.7");

        MockServerWebExchange authExchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/files")
                        .header("X-User-Id", "88")
                        .header("X-Real-IP", "198.51.100.7")
                        .build());
        assertThat(resolver.resolve(authExchange).block()).isEqualTo("user:88");
    }
}
