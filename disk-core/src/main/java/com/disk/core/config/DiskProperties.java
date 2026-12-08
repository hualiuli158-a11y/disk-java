package com.disk.core.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Data
@Component
@ConfigurationProperties(prefix = "disk")
public class DiskProperties {

    private Jwt jwt = new Jwt();
    private Storage storage = new Storage();
    private Upload upload = new Upload();

    @Data
    public static class Jwt {
        private String secret = "0123456789abcdef0123456789abcdef";
        private String issuer = "disk";
        private Duration expire = Duration.ofHours(24);
    }

    @Data
    public static class Storage {
        /**
         * local 或 grpc（生产环境对接 C++ gRPC 存储节点）
         */
        private String type = "local";
        private String localRoot = "./local-storage";
        private String grpcHost = "127.0.0.1";
        private int grpcPort = 50051;
        private boolean grpcTlsEnabled = false;
        private String grpcCaCertPath;
        private String grpcClientCertPath;
        private String grpcClientKeyPath;
        private long grpcTimeoutSeconds = 300;
    }

    @Data
    public static class Upload {
        private long maxFileBytes = 100L * 1024 * 1024;
        private int concurrentPerUser = 2;
        private int concurrentGlobal = 16;
    }
}
