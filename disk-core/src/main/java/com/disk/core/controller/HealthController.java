package com.disk.core.controller;

import com.disk.storage.ObjectStorageClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@Tag(name = "5. 健康探活", description = "存活探针与就绪探针")
@RestController
@RequiredArgsConstructor
public class HealthController {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectStorageClient storageClient;

    @Operation(summary = "存活探针 (Liveness)")
    @SecurityRequirements
    @GetMapping("/livez")
    public Map<String, String> livez() {
        return Map.of("status", "ok");
    }

    @Operation(summary = "就绪探针 (Readiness)", description = "检查 MySQL 与对象存储连通性")
    @SecurityRequirements
    @GetMapping("/readyz")
    public ResponseEntity<Map<String, Object>> readyz() {
        boolean dbOk = checkDatabase();
        boolean storageOk = storageClient.isHealthy();
        HttpStatus status = (dbOk && storageOk) ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).body(Map.of(
                "status", (dbOk && storageOk) ? "ready" : "degraded",
                "database", dbOk ? "up" : "down",
                "storage", storageOk ? "up" : "down"
        ));
    }

    private boolean checkDatabase() {
        try {
            Integer one = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            return one != null && one == 1;
        } catch (Exception e) {
            return false;
        }
    }
}
