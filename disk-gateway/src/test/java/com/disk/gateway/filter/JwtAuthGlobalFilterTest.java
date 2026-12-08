package com.disk.gateway.filter;

import com.disk.common.auth.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class JwtAuthGlobalFilterTest {

    private final JwtService jwtService = new JwtService(
            "0123456789abcdef0123456789abcdef",
            "disk",
            Duration.ofMinutes(15)
    );
    private final JwtAuthGlobalFilter filter = new JwtAuthGlobalFilter(jwtService);

    @Test
    void shouldAllowLoginWithoutTokenAndInjectRequestId() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/login").build());
        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            forwarded.set(ex);
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        assertThat(forwarded.get()).isNotNull();
        assertThat(forwarded.get().getRequest().getHeaders().getFirst(JwtAuthGlobalFilter.HEADER_REQUEST_ID))
                .isNotBlank();
    }

    @Test
    void shouldRejectApiRequestWithoutToken() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/quota").build());
        GatewayFilterChain chain = ex -> Mono.error(new AssertionError("Should not reach downstream"));

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void shouldForwardPrincipalHeadersForValidJwt() {
        String token = jwtService.generateToken(77L, "bob");
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/quota")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .build());
        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            forwarded.set(ex);
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        assertThat(forwarded.get()).isNotNull();
        HttpHeaders headers = forwarded.get().getRequest().getHeaders();
        assertThat(headers.getFirst(JwtAuthGlobalFilter.HEADER_USER_ID)).isEqualTo("77");
        assertThat(headers.getFirst(JwtAuthGlobalFilter.HEADER_USERNAME)).isEqualTo("bob");
        assertThat(headers.getFirst(JwtAuthGlobalFilter.HEADER_REQUEST_ID)).isNotBlank();
    }
}
