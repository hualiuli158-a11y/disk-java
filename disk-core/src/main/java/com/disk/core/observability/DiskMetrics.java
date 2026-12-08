package com.disk.core.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 业务自定义 Prometheus 监控指标：
 * - disk_upload_total{result, instant}: 统计上传成功率与秒传命中率
 * - disk_storage_put_duration_seconds: 统计写入底层 C++ gRPC 对象存储的耗时分布（P50/P95/P99）
 */
@Component
@RequiredArgsConstructor
public class DiskMetrics {

    private final MeterRegistry meterRegistry;

    public void recordUpload(boolean success, boolean instantUpload) {
        meterRegistry.counter(
                "disk_upload_total",
                "result", success ? "success" : "failed",
                "instant", String.valueOf(instantUpload)
        ).increment();
    }

    public void recordStoragePutDuration(long durationNanos) {
        Timer.builder("disk_storage_put_duration_seconds")
                .description("Duration of streaming object put to C++ gRPC storage")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(meterRegistry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }
}
