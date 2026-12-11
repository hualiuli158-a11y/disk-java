package com.disk.core.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 业务自定义 Prometheus 监控指标：
 * - disk_upload_total{result, instant}: 统计上传成功率与秒传命中率
 * - disk_storage_put_duration_seconds: 开启服务端可聚合 Histogram 桶（_bucket），支持多实例部署下通过 histogram_quantile 聚合 P95/P99
 * - disk_storage_cleanup_dlq_exhausted_total: 死信重放耗尽告警计数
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
                .publishPercentileHistogram()
                .register(meterRegistry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    public void recordDlqExhausted() {
        meterRegistry.counter("disk_storage_cleanup_dlq_exhausted_total").increment();
    }
}
