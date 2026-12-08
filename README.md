# Disk Java（栖盘 Java 分布式高并发控制面）

基于 **Spring Boot 3.3 + JDK 21 + MyBatis-Plus + Redis + gRPC-Java** 构建的分布式云盘控制面，与线上 [hualiuli158-a11y/disk](https://github.com/hualiuli158-a11y/disk) 的 MySQL 表结构、HTTP 接口契约以及 **C++ gRPC 对象存储节点（`objectstorage.v1.ObjectStorage`）** 保持完全兼容。

## 模块划分

```text
disk-java
├── deploy/
│   └── docker-compose-mid.yml   # 一键拉起 MySQL 8 + Redis 7 + RabbitMQ
├── disk-common/                 # 公共能力：统一异常、JWT、ThreadLocal 上下文、Redis Lua 原子脚本
├── disk-storage-grpc/           # 跨语言对象存储客户端（编译 object_storage.proto，流式 Put/Get/Delete/List + mTLS + 本地降级）
└── disk-core/                   # 核心控制面微服务（对齐线上 6 张表与核心 API）
```

## 快速构建与测试

```powershell
# 编译并运行单元测试（自动通过 protobuf-maven-plugin 生成 Java gRPC Stub）
mvn clean test
```

## 本地启动中间件与服务

```powershell
# 1. 启动 MySQL / Redis / RabbitMQ
docker compose -f deploy/docker-compose-mid.yml up -d

# 2. 启动核心服务（默认使用 local 存储，对接 C++ 节点时设置 STORAGE_TYPE=grpc）
cd disk-core
mvn spring-boot:run
```

## 演进路线

- [x] **阶段 1**：多模块工程骨架、`object_storage.proto` Java 流式 gRPC 客户端（支持 mTLS）、6 张核心表实体与账号/健康检查链路
- [x] **阶段 2**：接入 `disk-common/src/main/resources/lua/` 实现分布式并发上传限流与 Redis Lua 原子预扣配额；目录管理（防循环移动）、文件流式上传/下载/秒传、编程式短事务与失败补偿、Caffeine + Redis 二级元数据缓存
- [x] **阶段 3**：回收站软删除/恢复/永久删除；本地消息表（`outbox_events`）+ RabbitMQ 异步清理 C++ 物理对象（Redis 消费幂等 + 指数退避重试 + 死信队列 DLQ）；分布式定时巡检（回收站自动过期清理 + C++ `List` 游标分页孤儿对象扫描）
- [ ] **阶段 4**：拆分 `disk-gateway`、多实例集群部署、JMeter/wrk 对比压测（Java 集群版 vs Go/C++ 单机版）与 JVM/Tomcat/HikariCP 调优报告
