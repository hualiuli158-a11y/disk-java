# 阶段 4：网关治理、可观测性与压测调优实战指南

本指南用于指导你跑出**可用于简历和面试的真实对比压测与 JVM/线程池调优数据**。

---

## 一、一键拉起全套环境与监控大盘

```powershell
# 1. 启动基础中间件（MySQL 8 / Redis 7 / RabbitMQ）
docker compose -f deploy/docker-compose-mid.yml up -d

# 2. 启动可观测性栈（Prometheus:9090 + Grafana:3000，默认账号 admin/admin123）
docker compose -f deploy/docker-compose-observability.yml up -d

# 3. 分别启动 disk-core (8080) 与 disk-gateway (8000)
mvn -pl disk-core spring-boot:run
mvn -pl disk-gateway spring-boot:run
```

打开 Prometheus（`http://localhost:9090/targets`）确认 `disk-core` 和 `disk-gateway` 状态均为 `UP`，核心指标包括：
- **JVM 内存与 GC**：`jvm_memory_used_bytes`、`jvm_gc_pause_seconds_max`
- **Tomcat 线程池**：`tomcat_threads_busy_threads`、`tomcat_threads_current_threads`
- **HikariCP 数据库连接池**：`hikaricp_connections_active`、`hikaricp_connections_pending`
- **自定义业务指标**：`disk_upload_total{result, instant}`、`disk_storage_put_duration_seconds`

---

## 二、同场景对比压测（Java 集群版 vs Go/C++ 单机版）

使用 [k6-benchmark.js](../scripts/k6-benchmark.js) 对不同后端执行完全一致的压测阶梯：

```powershell
# 压测 Java 网关入口（含 JWT 统一鉴权 + Redis 令牌桶限流）
k6 run -e BASE_URL=http://127.0.0.1:8000 scripts/k6-benchmark.js

# 直连压测 Java disk-core（对比网关代理损耗）
k6 run -e BASE_URL=http://127.0.0.1:8080 scripts/k6-benchmark.js
```

建议将压测结果整理成如下对比表放入 README / 简历：

| 场景 | 并发 VU | QPS | P95 延迟 | P99 延迟 | 错误率 | 瓶颈与优化说明 |
| :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| 优化前（默认参数） | 100 | _待实测_ | _待实测_ | _待实测_ | _待实测_ | HikariCP 排队 / Tomcat 线程阻塞 |
| 优化后（调优参数） | 100 | _待实测_ | _待实测_ | _待实测_ | _待实测_ | 调大连接池 + 开启 L1/L2 缓存 |

---

## 三、面试杀手锏：JVM / 线程池 / 连接池调优演练

为了在面试里讲出真实的排障经历，建议按下面 3 步亲自制造并定位一次瓶颈：

1. **刻意制造连接池瓶颈**：把 `application.yml` 中 `hikari.maximum-pool-size` 临时调成 `3`，跑 `k6-benchmark.js`。
2. **用 `jstack` / Grafana / Arthas 抓取证据**：
   - 在 Grafana 观察 `hikaricp_connections_pending` 飙升；
   - 执行 `jstack <pid>` 或 Arthas `thread -b` / `trace com.disk.core.service.FileService upload`，亲眼看到大量 Tomcat 工作线程卡在 `HikariPool.getConnection()`。
3. **验证优化效果**：
   - 合理配置 `hikari.maximum-pool-size`（如 `CPU核数 * 2 + 1` 至 `20`）与 `server.tomcat.threads.max`；
   - 对比优化前后 P99 延迟与吞吐变化，配合 `DiskMetrics` 的 `disk_storage_put_duration_seconds` 证明长耗时 I/O 已移出数据库事务。
