# 阶段 2 代码深度解析：从单机并发到 Java 分布式高并发

本文档对应 `disk-java` 阶段 2 提交（`d44f044`）的核心代码，专门用于**源码精读**与**面试深度复盘**。所有设计均结合你已有的 C++ / Linux 底层并发经验做对照。

---

## 一、全景视角：一次 `POST /api/files` 上传请求的完整链路

在看细节前，先记住这条从网络接入到落盘提交的完整链路（对应 `FileController.uploadFile` → `FileService.upload`）：

```mermaid
sequenceDiagram
    autonumber
    participant Client as 客户端/前端
    participant Inter as JwtAuthInterceptor
    participant Ctrl as FileController
    participant Svc as FileService
    participant Redis as Redis (Lua 原子脚本)
    participant Grpc as C++ gRPC Storage
    participant DB as MySQL (InnoDB)

    Client->>Inter: POST /api/files (Bearer JWT + Multipart)
    Inter->>Inter: 校验 JWT，写入 ThreadLocal(UserContext)
    Inter->>Ctrl: 放行进入 Controller
    Ctrl->>Svc: upload(userId, folderId, multipartFile)

    rect rgb(235, 245, 255)
        Note over Svc,Redis: 1. 分布式并发准入 & 配额预扣（事务外）
        Svc->>Redis: EVAL upload_concurrency_acquire.lua
        alt 超出单用户/全局上限
            Redis-->>Svc: 返回 0 或 -1
            Svc-->>Client: 429 Too Many Requests
        end
        Svc->>Redis: EVAL quota_reserve.lua (未命中则回源 MySQL SET NX)
        alt 配额不足
            Redis-->>Svc: 返回 0
            Svc-->>Client: 507 Quota Exceeded
        end
    end

    rect rgb(245, 255, 240)
        Note over Svc,Grpc: 2. 边读边算 SHA-256 & 内容去重（事务外）
        Svc->>Svc: 流式写入临时文件并计算 SHA-256
        Svc->>DB: SELECT physical_files WHERE sha256 = ?
        alt 物理对象不存在（非秒传）
            Svc->>Grpc: Put(stream 64KiB chunks)
            Grpc-->>Svc: PutReply(size)
        else 物理对象已存在（秒传命中）
            Note over Svc: 跳过 gRPC 写入，直接复用 storage_key
        end
    end

    rect rgb(255, 248, 235)
        Note over Svc,DB: 3. 编程式短事务提交元数据（毫秒级）
        Svc->>DB: BEGIN (TransactionTemplate)
        Svc->>DB: UPDATE users SET used_quota=used_quota+? WHERE id=? AND used_quota+?<=quota_limit
        Svc->>DB: INSERT/SELECT physical_files + INSERT files + INSERT file_versions
        Svc->>DB: COMMIT
    end

    Note over Svc,Grpc: 若第 3 步失败：catch 中删新写入对象 + 回滚 Redis 配额
    Note over Svc,Redis: finally：删临时文件 + EVAL upload_concurrency_release.lua
    Note over Inter: afterCompletion：UserContext.clear() 防止线程复用串号
```

---

## 二、核心模块 1：Redis + Lua 分布式并发限流与配额预扣

### 对应文件
- [upload_concurrency_acquire.lua](../disk-common/src/main/resources/lua/upload_concurrency_acquire.lua) & [upload_concurrency_release.lua](../disk-common/src/main/resources/lua/upload_concurrency_release.lua)
- [RedisUploadConcurrencyGuard.java](../disk-common/src/main/java/com/disk/common/concurrency/RedisUploadConcurrencyGuard.java)
- [quota_reserve.lua](../disk-common/src/main/resources/lua/quota_reserve.lua) & [quota_rollback.lua](../disk-common/src/main/resources/lua/quota_rollback.lua)
- [RedisQuotaGuard.java](../disk-common/src/main/java/com/disk/common/concurrency/RedisQuotaGuard.java)

### 1. 为什么不能用 Java 单机锁（`synchronized` / `Semaphore`）？
在 `disk_gin_cpp` 里，单进程可以用 `std::mutex` + 内存计数器控制每用户最多 2 个并发上传。但在 Java 微服务集群中，通常会部署多个 `disk-core` 实例（多个独立 JVM 进程，虚拟内存互不相通）。如果用单机 `Semaphore(2)`，部署 4 台机器后，同一用户就能同时发起 8 个上传，限流彻底失效。

### 2. 为什么必须把逻辑写进 Lua，而不能在 Java 里 `GET` 再 `INCR`？
这本质上就是多线程 `i++` 非原子问题的**分布式版本**：
- Java 节点 A 执行 `GET user:1` 读到 `1`（未达上限 2）；
- 同一微秒，Java 节点 B 也执行 `GET user:1` 读到 `1`；
- 节点 A 和节点 B 双双执行 `INCR`，结果变成 `3`，突破了上限。

Redis 执行命令采用**单线程事件循环**（类似单线程 `EventLoop`）。将“读取 → 判断上限 → 自增 → 设置 TTL”封装为一段 Lua 脚本交给 Redis 执行，Redis 会将其作为一个**不可分割的原子指令**一次性跑完，中间不会穿插其他客户端命令。

### 3. 面试高频细节追问
1. **为什么 `acquire` 脚本每次 `INCR` 后都要 `EXPIRE`？**
   - 防止某个 Java 节点在上传中途崩溃（`kill -9`、OOM 或断电），代码没走到 `finally` 中的 `release()`，导致用户的并发名额永久卡死。TTL 是兜底自愈机制。
2. **为什么 `release` 和 `rollback` 脚本要判断 `<= 1` 或 `< 0`？**
   - 假设某次上传异常耗时超过了 TTL，Key 已经自动过期被删；随后上传结束又触发了 `release()`。如果直接无脑 `DECR`，Redis 会把不存在的 Key 减成 `-1`，导致后续能多放行一个并发请求。
3. **既然 Redis 已经预扣了配额，为什么 MySQL 里还要再写一条原子条件 `UPDATE`？**
   - 见 [UserMapper.java](../disk-core/src/main/java/com/disk/core/mapper/UserMapper.java)：
     ```sql
     UPDATE users SET used_quota = used_quota + #{delta}
     WHERE id = #{userId} AND used_quota + #{delta} <= quota_limit
     ```
   - **分工不同**：
     - **Redis Lua** 是**前置快速挡板**：在消耗网络带宽和 C++ 存储磁盘 I/O 之前，花 <1ms 拦截掉明显超配额的请求；且 Redis 宕机时我们做了降级放行（`catch` 返回 `false`），保证缓存故障不拖垮主链路。
     - **MySQL 原子条件 UPDATE** 是**最终一致性底线**：InnoDB 执行单条 `UPDATE` 时会自动对匹配的主键行加排他锁（X Lock），语句结束即释放。相比 `SELECT ... FOR UPDATE` 先查再改，持锁时间极短，能显著降低并发事务死锁概率。
4. **缓存冷启动时的 `setIfAbsent`（`SET NX`）有什么讲究？**
   - 见 `RedisQuotaGuard.reserve()`：当 Lua 返回 `-1` 表示缓存未初始化时，回源 MySQL 加载 `used_quota`，并用 `setIfAbsent` 写入 Redis 再重试一次 Lua。使用 `SET NX` 而非直接 `SET`，是为了防止并发请求 A、B 同时回源时，旧值覆盖了另一个线程刚刚预扣过的新值。

---

## 三、核心模块 2：长事务拆分、秒传去重与失败补偿

### 对应文件
- [FileService.java](../disk-core/src/main/java/com/disk/core/service/FileService.java)
- [FileController.java](../disk-core/src/main/java/com/disk/core/controller/FileController.java)

### 1. 为什么 `upload()` 绝不能直接加 `@Transactional`？
这是 Java 后端最经典的线上事故原因之一：
- **长事务拖垮数据库连接池**：Spring 的 `@Transactional` 会在方法一开始就从 HikariCP 借走一条 MySQL 连接。`upload()` 内部包含读取客户端上传流、计算 SHA-256、通过 gRPC 流式写入 C++ 存储节点，可能耗时数秒甚至数十秒。
- 如果连接池 `maximum-pool-size = 20`，只要同时有 20 个慢网速用户上传，所有 MySQL 连接都会被占满，其他用户的登录、查目录、搜索请求全部卡死并抛出 `SQLTransientConnectionException`（连接获取超时）。
- **正确做法（`TransactionTemplate` 编程式短事务）**：把所有耗时的磁盘/网络/RPC 操作全部移到事务外，**只把最后几毫秒的数据库元数据写入（扣配额 + 插表）放进 `transactionTemplate.execute(...)`**。

### 2. 秒传与并发上传同一新文件的边界处理
- **显式秒传（`POST /api/files/instant`）**：前端先算好文件 SHA-256，后端查 `physical_files` 命中后直接写逻辑记录，零流量上传。
- **隐式去重（`POST /api/files`）**：即使走普通上传，算完 SHA-256 发现 `physical_files` 已有记录，也会跳过 `storageClient.put(...)`。
- **并发边界推演（面试加分题）**：
  - *问：如果用户 A 和用户 B 在同一毫秒上传完全相同的全新文件（SHA-256 相同），两人都查到 `physical_files` 为空，于是两人都写了 C++ 存储节点（不同 `storage_key`），接着同时进入 MySQL 短事务插入 `physical_files`，会发生什么？*
  - *答*：`physical_files.sha256` 有唯一索引 `idx_physical_files_sha256`。先提交的事务成功，后提交的事务会触发 `DuplicateKeyException`。我们在 `commitFileMetadata()` 里捕获了 `DuplicateKeyException`，改为重新查询已存在的 `physical_files` 记录并复用其 ID，保证两次上传都能成功。
  - *延伸思考*：后提交的那个请求虽然复用了先提交的 `physical_files`，但它自己刚写进 C++ 存储节点的那份副本就成了无引用的**孤儿对象**——这正是**阶段 3 定时调用 C++ `List(after_key, limit)` 扫孤儿对象**要解决的真实场景！

### 3. 事务失败的补偿逻辑（`compensateFailure`）
如果短事务因并发配额不足或同名冲突回滚：
1. 调用 `quotaGuard.rollback(...)` 回滚 Redis 预扣的配额；
2. 如果本次新写入了 C++ 存储对象（`newlyStoredKey != null`），调用 `storageClient.delete(newlyStoredKey)` 同步清理；
3. 如果同步 `delete` 恰好遭遇网络抖动失败，当前先记录 error 日志，阶段 3 将升级为**本地消息表（Outbox）+ MQ 异步重试**。

---

## 四、核心模块 3：二级缓存（Caffeine + Redis）与 HTTP 304 协商

### 对应文件
- [FileMetadataCache.java](../disk-core/src/main/java/com/disk/core/cache/FileMetadataCache.java)
- [FileController.java](../disk-core/src/main/java/com/disk/core/controller/FileController.java)

### 1. 读路径与写路径
- **读路径**：`Caffeine（JVM 堆内，纳秒级，TTL 2 分钟，最多 10,000 条）` → `Redis（跨机共享，毫秒级，TTL 15 分钟）` → `MySQL（回源并回填 L2 & L1）`。
- **写路径**：在 `renameFile()` / `moveFile()` 更新数据库后，调用 `metadataCache.evict(fileId)` 主动清理 L1 和 L2。

### 2. 集群环境下的 L1 一致性思考（大厂高频面试题）
- **问题**：部署节点 A 和节点 B 两个 `disk-core` 实例。用户下载一次后，节点 A 和节点 B 的 Caffeine 都缓存了旧文件名；接着用户在节点 A 重命名文件，节点 A 清掉了自己的 Caffeine 和公共 Redis，但**节点 B 的本地 Caffeine 仍是旧值**。
- **工程权衡**：
  - 方案 1（当前）：设置较短的 L1 TTL（2 分钟），接受最多 2 分钟的最终一致（对于文件名变更可接受，但权限变更不可接受）；
  - 方案 2（进阶优化）：在 `evict()` 时发布一条 **Redis Pub/Sub 消息**（如 `channel: disk:cache:evict`，payload 为 `fileId`），所有节点订阅该频道并在收到消息后清理各自的 Caffeine 本地缓存。

### 3. 下载接口的 `ETag` / `If-None-Match` 304 协商
在 `FileController.downloadFile` 中，直接用内容哈希 `meta.sha256()` 作为 `ETag`。浏览器再次下载同一文件时携带 `If-None-Match`，若哈希一致直接返回 `304 Not Modified`，**连 C++ gRPC 存储节点都不用调，零磁盘/带宽开销**。

---

## 五、核心模块 4：目录树防循环移动 & `ThreadLocal` 防泄漏

### 1. 目录防循环移动
- **对应文件**：[FolderService.java](../disk-core/src/main/java/com/disk/core/service/FolderService.java) 的 `moveFolder()`。
- **原理**：树结构 `root(1) -> A(10) -> B(20) -> C(30)`，若将 `A(10)` 移动到 `C(30)` 下，会形成死循环环路。代码从目标父目录 `C(30)` 的 `parentId` 不断向上回溯到根节点，一旦遇到 `cursorParentId == folderId` 立即拦截返回 `400`，同时设置最大深度保护 `guard > 256` 防止异常数据导致死循环。

### 2. `ThreadLocal` 防串号与内存泄漏
- **对应文件**：[UserContext.java](../disk-core/src/main/java/com/disk/common/auth/UserContext.java) & [JwtAuthInterceptor.java](../disk-core/src/main/java/com/disk/core/web/JwtAuthInterceptor.java)。
- **原理**：Tomcat 工作线程是**池化复用**的。每次请求结束必须在 `Interceptor.afterCompletion()` 中调用 `UserContext.clear()`（底层调用 `ThreadLocal.remove()`）：
  - 防止下一个复用该线程的请求读到上一个用户的身份（严重安全漏洞）；
  - 防止 `ThreadLocalMap` 中 Key（弱引用）被回收后，Value（强引用）因线程长期存活而无法 GC 导致的内存泄漏。

---

## 六、15 分钟实操消化清单（推荐在 IDEA 中完成）

不要只靠眼睛看，按下面 3 步动手跑一遍，这块的知识就会彻底长在你脑子里：

1. **Debug 单测 1（秒传路径）**：在 [FileServiceTest.java](../disk-core/src/test/java/com/disk/core/service/FileServiceTest.java) 的 `shouldSkipStoragePutWhenPhysicalFileAlreadyExists` 打断点，单步跟进 `FileService.upload()`，观察 `existingPhysical != null` 时如何跳过 `storageClient.put()`。
2. **Debug 单测 2（失败补偿路径）**：在 `shouldCompensateStorageAndQuotaWhenDbTransactionFails` 打断点，观察 `userMapper.incrementQuotaIfEnough` 返回 `0` 抛出 `QUOTA_EXCEEDED` 后，程序如何依次执行：
   - `storageClient.delete(...)` 清理刚写入的对象；
   - `quotaGuard.rollback(...)` 回滚 Redis 预扣配额；
   - `finally` 中的 `concurrencyGuard.release(...)` 释放并发名额。
3. **Debug 单测 3（防成环与二级缓存）**：分别运行 [FolderServiceTest.java](../disk-core/src/test/java/com/disk/core/service/FolderServiceTest.java) 和 [FileMetadataCacheTest.java](../disk-core/src/test/java/com/disk/core/cache/FileMetadataCacheTest.java)，体会 Mockito 单元测试如何不依赖真实 MySQL/Redis 就能验证核心并发与缓存逻辑。
