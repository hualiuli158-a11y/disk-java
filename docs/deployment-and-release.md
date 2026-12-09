# Disk-Java 云服务器部署与日常发版指南

本文档记录 `disk-java` 在云服务器（`https://hualiuli.online`）上的完整部署架构、**本地开发测试 → 线上发版**的标准工作流，以及日常运维与一键回滚方法。

---

## 一、核心问题直答

### 1. 我写了新代码，是在本地测试，还是直接丢到服务器上测？
**一定在本地先测完，再部署到服务器！** 标准流程分三层：

1. **第一层：本地单元测试（最快，几秒钟）**
   * 在项目根目录运行 `mvn test`，通过 Mockito 验证核心业务逻辑（配额、缓存、分布式锁、搜索、版本管理等），**不需要连线上数据库和 Redis**。
2. **第二层：本地联调测试（改了大功能/数据库/Redis 逻辑时）**
   * 如果你想在本地把服务真正跑起来用 Postman / Swagger 测，可以用本地 Docker 起一套开发用中间件：
     ```powershell
     docker compose -f deploy/docker-compose-mid.yml up -d
     ```
   * 然后在 IDEA 里直接启动 `DiskCoreApplication`（8080）和 `DiskGatewayApplication`（8000），访问 `http://127.0.0.1:8080/swagger-ui.html` 进行接口自测。
3. **第三层：发到线上后做冒烟检查**
   * 只有本地 `mvn clean package`（测试全绿）通过后，才把打包好的 JAR 发到云服务器，再验证 `https://hualiuli.online/readyz` 和关键页面。

### 2. 部署到服务器，是用 Docker 吗？每次改代码都要重新 build 镜像吗？
* **是的，线上全部运行在 Docker Compose 里**（容器隔离环境、自动重启、统一网络与内存限制）。
* **但日常改 Java 代码，不需要每次都 `docker build` 镜像！**
  * 我们目前在 `/srv/disk-java/compose.yaml` 里采用的是 **“官方 JRE 容器 + 挂载 JAR 包”** 的轻量化方案：容器本身使用 `eclipse-temurin:21-jre-alpine`，把宿主机 `/srv/disk-java/jars/*.jar` 以只读方式挂载进容器。
  * **好处**：国内服务器不用反复拉基础镜像或下载 Maven 依赖；你只需要在**本地打包 → `scp` 上传覆盖 JAR → `docker compose restart`**，全程不到 1 分钟即可完成发版。
  * *(注：如果未来有多台服务器集群部署或接入 GitHub Actions CI/CD，再切换成仓库根目录的 [Dockerfile](../Dockerfile) 构建不可变镜像推送到镜像仓库。)*

---

## 二、云服务器当前架构总览

服务器：`root@<YOUR_SERVER_IP>`（4C / 3.8G RAM / 40G Disk），域名：`https://hualiuli.online`

```text
用户浏览器 (HTTPS 443)
        │
        ▼
宿主机 Nginx (/etc/nginx/sites-available/default)
   ├── /                     ──▶ 127.0.0.1:8082 (disk-stack-frontend-1, React 前端)
   └── /login, /register,
       /api/*, /livez, /readyz ──▶ 127.0.0.1:8083 (disk-java-disk-gateway-1, Java 网关)
                                         │
                                         ▼ (Docker 内网 disk-stack_default)
                                   disk-core:8080 (核心业务服务)
                                    ├──▶ mysql:3306         (复用 /srv/disk-stack 原库)
                                    ├──▶ cpp-service:50051  (复用 mTLS 对象存储节点)
                                    ├──▶ redis:6379         (缓存 / 限流 / Lua 锁 / PubSub)
                                    └──▶ rabbitmq:5672      (异步物理对象清理 & DLQ)

[热备留存] 127.0.0.1:8081 ──▶ disk-stack-go-service-1 (原 Go 服务，随时可 1 秒回滚)
```

### 服务器目录说明
| 路径 | 作用 |
| :--- | :--- |
| `/srv/disk-stack/` | 原 Go + React + MySQL + C++ 存储的编排目录（含 `grpc-certs/` mTLS 证书） |
| `/srv/disk-java/` | Java 微服务栈编排目录 |
| `/srv/disk-java/compose.yaml` | `redis`、`rabbitmq`、`disk-core`、`disk-gateway` 编排文件 |
| `/srv/disk-java/.env` | 数据库密码、JWT 密钥、RabbitMQ 密码（权限 `600`，勿泄露） |
| `/srv/disk-java/jars/` | 挂载给容器的可执行 JAR 包与 SQL 迁移脚本 |
| `/etc/nginx/sites-available/default` | 当前生效的 Nginx 配置（指向 `8083`） |
| `/etc/nginx/sites-available/default.bak.go-8081` | 切流前备份的 Nginx 配置（指向原 Go 服务 `8081`） |

---

## 三、日常改代码 → 发版上线标准步骤（PowerShell）

假设你在本地 `e:\Java\disk` 修改了代码，按以下 4 步发布：

### 第 1 步：本地运行测试并打包
```powershell
cd e:\Java\disk
mvn clean package
```
确认输出 `BUILD SUCCESS`（所有单元测试通过），此时会生成：
* `disk-core\target\disk-core-0.1.0-SNAPSHOT.jar`
* `disk-gateway\target\disk-gateway-0.1.0-SNAPSHOT.jar`

### 第 2 步：上传新 JAR 到云服务器
只改了 `disk-core` 就只传 `disk-core`，两个都改了就一起传：
```powershell
$key = Join-Path $env:USERPROFILE '.ssh\id_ed25519_newserver'

# 只更新 disk-core 时：
scp -F none -i $key -o IdentitiesOnly=yes `
  "E:\Java\disk\disk-core\target\disk-core-0.1.0-SNAPSHOT.jar" `
  root@<YOUR_SERVER_IP>:/srv/disk-java/jars/

# 如果也改了 disk-gateway，顺手一起传：
scp -F none -i $key -o IdentitiesOnly=yes `
  "E:\Java\disk\disk-gateway\target\disk-gateway-0.1.0-SNAPSHOT.jar" `
  root@<YOUR_SERVER_IP>:/srv/disk-java/jars/
```

### 第 3 步：重启对应 Docker 容器
```powershell
$key = Join-Path $env:USERPROFILE '.ssh\id_ed25519_newserver'
ssh -F none -i $key -o IdentitiesOnly=yes root@<YOUR_SERVER_IP> "cd /srv/disk-java && docker compose restart disk-core"
# 若改了网关，则执行：docker compose restart disk-core disk-gateway
```
> **提示**：如果你修改了 `/srv/disk-java/compose.yaml` 或 `.env`（比如加了环境变量、调整了 JVM 内存），不能只用 `restart`，需要执行 `docker compose up -d` 让 Docker 重建容器使新配置生效。

### 第 4 步：验证线上健康状态与日志
等约 10 秒让 Spring Boot 启动完成，检查 `/readyz` 和日志：
```powershell
$key = Join-Path $env:USERPROFILE '.ssh\id_ed25519_newserver'
ssh -F none -i $key -o IdentitiesOnly=yes root@<YOUR_SERVER_IP> "curl -s https://hualiuli.online/readyz; echo ''; docker logs --tail 30 disk-java-disk-core-1"
```
看到 `{"storage":"up","database":"up","status":"ready"}` 即发版成功！

### 第 5 步：（可选）如果改了 `frontend/` 前端代码，打包并同步静态资源
线上 `disk-stack-frontend-1` 容器已将宿主机 `/srv/disk-java/frontend-dist` 挂载到 `/usr/share/nginx/html:ro`，日常更新前端也无需重新 `docker build`：
```powershell
cd e:\Java\disk\frontend
npm run build

$key = Join-Path $env:USERPROFILE '.ssh\id_ed25519_newserver'
tar -czf "$env:TEMP\frontend-dist.tar.gz" -C "E:\Java\disk\frontend\dist" .
scp -F none -i $key -o IdentitiesOnly=yes "$env:TEMP\frontend-dist.tar.gz" root@<YOUR_SERVER_IP>:/srv/disk-java/frontend-dist.tar.gz
ssh -F none -i $key -o IdentitiesOnly=yes root@<YOUR_SERVER_IP> "rm -rf /srv/disk-java/frontend-dist/* && tar -xzf /srv/disk-java/frontend-dist.tar.gz -C /srv/disk-java/frontend-dist && chmod -R a+rX /srv/disk-java/frontend-dist && rm -f /srv/disk-java/frontend-dist.tar.gz"
```

### 第 6 步：提交代码到 Git
```powershell
git status
git add -A
git commit -m "feat/fix: 简要说明本次改动"
```

---

## 四、如果新代码涉及数据库表结构变更怎么办？

如果新功能需要加表或加字段：
1. 在 `disk-core/src/main/resources/db/migration/` 新增一份**幂等**的 SQL 文件（使用 `CREATE TABLE IF NOT EXISTS` 等）；
2. **先执行 SQL 变更，再重启 Java 容器**（防止新代码启动后查询不存在的列报错）；
3. 执行示例：
   ```bash
   # 在服务器上执行
   set -a; source /srv/disk-stack/go.env; set +a
   docker exec -i disk-stack-mysql-1 mysql -u"${DB_USER}" -p"${DB_PASSWORD}" "${DB_NAME}" < /srv/disk-java/jars/你的新迁移.sql
   ```

---

## 五、常用线上运维 & 排障命令

登录服务器：
```powershell
$key = Join-Path $env:USERPROFILE '.ssh\id_ed25519_newserver'
ssh -F none -i $key -o IdentitiesOnly=yes root@<YOUR_SERVER_IP>
```

连上服务器后常用命令：
```bash
# 1. 查看所有容器状态
docker ps

# 2. 实时查看 Java 业务/网关日志
docker logs -f --tail 100 disk-java-disk-core-1
docker logs -f --tail 100 disk-java-disk-gateway-1

# 3. 查看各容器实时 CPU / 内存占用
docker stats --no-stream

# 4. 进入 Redis 查看缓存 Key（验证缓存/限流是否生效）
docker exec -it disk-java-redis-1 redis-cli KEYS "disk:*"

# 5. 查看宿主机内存与磁盘
free -h && df -h /
```

---

## 六、一键回滚到原 Go 服务（应急预案）

如果发版后发现线上有严重异常，可以 **1 秒无损切回原 Go 服务**（`disk-stack-go-service-1` 仍在 `127.0.0.1:8081` 运行）：

```bash
cp /etc/nginx/sites-available/default.bak.go-8081 /etc/nginx/sites-available/default
nginx -t && nginx -s reload
```

修好 Java 问题后，再切回 `8083`：
```bash
sed -i 's|proxy_pass http://127.0.0.1:8081;|proxy_pass http://127.0.0.1:8083;|g' /etc/nginx/sites-available/default
nginx -t && nginx -s reload
```
