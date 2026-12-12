# 本地开发与启动检查

此文档只提供可移植入口，不公开演示账号密码或旧设备绝对路径。

## 编译与验证
运行依赖图数据库的本地测试前，按[读投影手册](docs/ops/kuzu-read-projection.md#导出构建和发布)安装 LadybugDB 0.23.0 扩展。

```bash
./mvnw -B verify
cd frontend && npm ci && npm run build && cd ..
```

## Docker Compose（需具备 Docker 环境）
```bash
cp .env.example .env
# 修改 .env 中全部密码、管理员初始口令和服务间令牌（不要提交）
docker compose config
docker compose up -d --build
docker compose ps
docker compose logs --tail=100
```

`compose.yaml` 与 `ops/compose/compose.server.yaml` 是部署配置，不表示目标机器上已实际启动。请勿对生产环境使用测试脚本。

## 其他运行方式
原生开发脚本可参照 `ops/local/`，其中部分脚本依赖原开发者 Windows 路径，跨平台使用前需要检查、修订。已有 systemd 方案位于 `ops/deploy/`，涉及服务器权限、备份和部署操作必须由被授权成员按实际环境执行。

## 排错优先级
1. 查看进程健康检查、端口监听（`8081` Core / `8082` Ingestion / `8083` Query）与 Nginx 代理前缀。
2. 检查 PostgreSQL 三库各自 Flyway 版本及双 Redis 连接（`6379` 会话 / `6380` 缓存，口令不可混用）。
3. 检查 query 投影水位，勿把「数据在 core 但 query 尚未重建」视为导入失败。
4. 若启用 LadybugDB / 嵌入式 Lucene 只读投影（`CN_KUZU_ENABLED=true`），核对 `CN_KUZU_SNAPSHOT_ROOT/active` 指针、快照目录内 `projection.lbug` 与伴生 `lucene/` 权限，以及 `(generation, revision)` 是否与 Core 公开屏障一致；关闭 `CN_KUZU_LUCENE_ENABLED=false` 可一键回退至 LadybugDB FTS，关闭 `CN_KUZU_ENABLED=false` 可回退至 PostgreSQL。
5. 查看 Outbox/Inbox 积压与任务失败原因，避免直接重置数据库。

详细运维与 1 亿实库部署说明见 [docs/ops/kuzu-read-projection.md](docs/ops/kuzu-read-projection.md) 与 [docs/README.md](docs/README.md)。
