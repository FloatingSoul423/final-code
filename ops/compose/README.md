# ops/compose — 容器化拓扑

## 这一目录的职责

承载**服务器部署**使用的容器定义。本机开发走 `ops/local` 下的原生二进制脚本（原因见下）。

| 文件 | 作用 |
| --- | --- |
| `../../compose.yaml` | 全栈基础拓扑：PostgreSQL 16 + 两个 Redis + 三个服务 + nginx + 可选 AI 辅助（RapidOCR / FastEmbed / Ollama） |
| `compose.server.yaml` | 服务器覆盖：不外露数据库、图库与后端端口，只保留前端一个入口 |
| `compose.observability.yaml` | 可观测性覆盖：Prometheus + Grafana + Alertmanager（抓取三服务指标与 Kùzu/Lucene 检索分位延迟） |
| `compose.huawei-32g.yaml` | 华为云 32 GiB 经济只读挂载覆盖：将预构建 Kùzu 缓冲池限额设为 14 GiB（64G/128G 高配机可按环境变量调高） |
| `compose.test-infra.yaml` | 隔离测试基础设施：PostgreSQL 16 + Redis 8 + Neo4j 5.26（不构建应用镜像，端口/数据卷与开发环境分开） |
| `init-databases.sh` | 数据卷首启时创建三个库与六个角色（owner/app 分离）；开发与测试基础设施共用同一份定义 |
| `maven-settings.xml` | 容器内 Maven 构建参数（阿里云镜像，不指定本地仓库路径） |

服务镜像定义位于各自的服务目录：`services/*/Dockerfile`；前端镜像定义位于 `frontend/Dockerfile`，
配套 `frontend/nginx.conf`。

## 读投影引擎（Kùzu + 嵌入式 Lucene / 可选 Neo4j 对照）

- **当前主推读投影（ADR-006 + ADR-007）**：由 `query-service` 独占只读挂载预构建快照目录（`CN_KUZU_SNAPSHOT_ROOT`，含 `projection.kuzu` 与可选伴生 `lucene/`），默认通过 `CN_KUZU_ENABLED=true`、`CN_KUZU_PUBLIC_SEARCH_ENABLED=true`、`CN_KUZU_LUCENE_ENABLED=true` 启用，不新增独立图库或独立搜索集群容器，详细参数见 [docs/ops/kuzu-read-projection.md](../../docs/ops/kuzu-read-projection.md)。
- **历史 Neo4j 路由（ADR-005）**：`compose.yaml` 仍保留 Neo4j 5.26 Community 服务作为对照与回退，query-service 的 Neo4j 图投影**默认关闭**（`CN_QUERY_GRAPH_ENABLED=false`）；图库不可用或投影落后时自动降级回 PostgreSQL。

隔离测试基础设施不要用本文件：

```bash
export CN_TEST_PG_SUPERUSER_PASSWORD='...'
export CN_TEST_REDIS_PASSWORD='...'
export CN_TEST_NEO4J_PASSWORD='...'
bash ops/verify/test-infra-smoke.sh up
```

它使用独立的 `CN_TEST_*` 变量名与卷名前缀，避免测试操作误连开发库/开发图库。
`compose.test-infra.yaml` 与 `ops/verify/test-infra-smoke.sh` **未在本机启动验证**（原因同上：
本机 Docker 守护进程不可用），只做过 YAML 解析与脚本语法检查。

## 为什么本机不用这套拓扑

本机 Docker Desktop 依赖 WSL2，而 WSL 被安全策略拦截，容器无法启动。因此本机开发改用
D 盘原生二进制运行 PostgreSQL 16 与 Redis 8，启动脚本为 `ops/local/start-infra.sh`。

**后果必须说清楚**：`compose.yaml` 与 `compose.server.yaml` **未在本机验证过**。它们的路径前缀
约定、环境变量名、端口映射都按已在本机跑通的原生部署对齐，但「对齐了」不等于「验证了」。

## 用法

```bash
# 在仓库根执行
cp .env.example .env          # 至少填 CN_BOOTSTRAP_ADMIN_PASSWORD，其余改成非默认值
docker compose up -d --build
docker compose ps             # 等 healthcheck 全部 healthy

# 服务器
docker compose -f compose.yaml -f ops/compose/compose.server.yaml up -d --build

# 停止并保留数据
docker compose down

# 停止并删除数据（会丢全部数据，只在确认不需要时执行）
docker compose down -v
```

默认入口：`http://<host>:8080/`（`CN_WEB_PORT` 可改）。前端经 nginx 同源代理三个后端，
`/core`、`/ingest`、`/query` 三个前缀分别转发到对应服务——与开发期 vite 代理的路径约定一致。

## 首次启动会自动发生什么

1. PostgreSQL 数据卷为空 → 执行 `init-databases.sh`，创建 `core_db` / `ingestion_db` / `query_db`
   与各自的 owner/app 角色，并撤销 `PUBLIC` 连接权限。
2. 三个服务启动，各自的 Flyway 用 **owner 账号**执行迁移（`core` 有 V1–V8，`ingestion` 有 V1–V3，
   `query` 有 V1–V2）。迁移脚本内含对 app 账号的 `GRANT`，因此运行账号的权限随表结构演进一起被审计。
3. `core-service` 在库中不存在活跃平台管理员时，用 `CN_BOOTSTRAP_ADMIN_*` 创建一次引导管理员，
   之后自动跳过。

## 需要注意的三个失败模式

这三条都不是「配置写错了」，而是配错之后症状看起来像别的问题：

1. **服务间令牌不一致**。`CN_QUERY_SERVICE_TOKEN` 在 core 与 query 两侧必须是同一个值。不一致时
   事件会被 403 拒收，现象是**查询侧水位不动**，日志里没有明显异常。
2. **迁移账号与运行账号写反**。运行账号没有 DDL 权限，Flyway 用它会在启动时直接失败并退出。
   反过来（服务用 owner 账号连库）不会立刻失败，而是悄悄绕过了「运行账号无 DDL」这条约束。
3. **`CN_CACHE_REDIS_PASSWORD` 与 `CN_SESSION_REDIS_PASSWORD` 混用**。两个实例的口令不同，
   混用后症状是「登录态偶发丢失」，而不是连接被拒——另一个实例的口令校验会直接拒绝连接，
   这个则会连上但读写不到会话。

## 待实测项

以下各项在容器拓扑下**尚未实测**，不得据此宣称部署拓扑已验证：

- 镜像构建是否成功（Maven 依赖在容器内能否全部拉到）
- 三个服务的启动顺序与 healthcheck 是否如预期收敛
- nginx 代理转发与 Cookie/CSRF 在容器网络下的行为
- 前端产物在 nginx 下的路由回退（`try_files` → `index.html`）
- 服务器覆盖配置的端口收敛与资源占用
