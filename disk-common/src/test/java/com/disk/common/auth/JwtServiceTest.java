package com.disk.common.auth;

import com.disk.common.exception.BizException;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    @Test
    void shouldGenerateAndParseToken() {
        JwtService jwtService = new JwtService(
                "0123456789abcdef0123456789abcdef",
                "disk",
                Duration.ofMinutes(15)
        );
        String token = jwtService.generateToken(42L, "alice");
        JwtService.TokenPrincipal principal = jwtService.parseToken(token);

        assertThat(principal.userId()).isEqualTo(42L);
        assertThat(principal.username()).isEqualTo("alice");
    }

    @Test
    void shouldRejectInvalidToken() {
        JwtService jwtService = new JwtService(
                "0123456789abcdef0123456789abcdef",
                "disk",
                Duration.ofMinutes(15)
        );
        assertThatThrownBy(() -> jwtService.parseToken("invalid.jwt.token"))
                .isInstanceOf(BizException.class);
    }
}
