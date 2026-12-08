package com.disk.core.config;

import com.disk.common.auth.JwtService;
import com.disk.storage.GrpcObjectStorageClient;
import com.disk.storage.LocalObjectStorageClient;
import com.disk.storage.ObjectStorageClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.nio.file.Path;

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
}
