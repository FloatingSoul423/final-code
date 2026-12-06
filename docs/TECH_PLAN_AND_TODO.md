# CognitaNexus 联合项目技术方案、技术栈与待做事项（Final 仓库基线）

> 更新日期：2026-12-04｜基准仓库：`https://github.com/FloatingSoul423/final-code.git`
>
> 本文档结合 **CognitaNexus 合作小组最新工程基线**（`main` `8d3fc05` / `dev` `8eeb74e` / `course-docs` `b6db8cd`）、**Perplexity 视觉规范（`DESIGN.md`）** 以及 **外部评估技术方案 PDF**，按当前实际服务器资源（华为云 **8 核 16 GiB / 100 GiB SSD / 10 Mbit/s**）制定可执行的技术路线与分工待办。

---

## 一、 仓库与分支整理现状

统一以 **`D:\ruanfen\final-code`**（对应 `https://github.com/FloatingSoul423/final-code.git`）作为唯一主开发仓库：

| 分支 | 用途 | 当前状态 |
| --- | --- | --- |
| `main` | 稳定可回滚基线 | `8d3fc05`（Java 21 + Spring Boot 3.5.16 + Vue 3 三服务基线） |
| `dev` | 日常集成与下一版开发 | `8eeb74e`（含 Neo4j 5.26 图投影候选 `ADR-005` 与 7-Job CI） |
| `course-docs` | 课程定稿索引与原始要求 | `b6db8cd`（已整理 `docs/course/` 5 份课程 PDF、定稿索引与 `ADR-001~004`） |
| `docs/design-system` | 前端设计系统规范 | `c42f343`（含基于 Perplexity 风格的 `DESIGN.md`） |
| `docs/tech-plan-and-todo` | 本文档所在分支 | 记录统一技术栈、方案取舍与分工待办 |

---

## 二、 统一技术栈（沿用合作小组方案 + 审慎吸收外部方案）

### 2.1 核心技术栈（已落地于 `dev`）
- **网关与前端**：Nginx（反向代理 `/core`、`/ingest`、`/query` + 静态托管 `/var/www/cn`）+ **Vue 3 + TypeScript + Vite + Pinia + Vue Router**（视觉规范遵循 `DESIGN.md`）。
- **后端微服务（Java 21 / Spring Boot 3.5.16 / Maven 多模块）**：
  - `core-service`（`:8081`）：身份认证、学者档案与认领、投稿与权威成果主数据、治理审核、审计日志、站内通知。
  - `ingestion-service`（`:8082`）：外部学术源适配（Crossref / OpenAlex 等）、限流退避、采集任务与原始暂存交接。
  - `query-service`（`:8083`）：公开检索、统计热点、合作网络、最短路径与读投影同步。
  - `libraries/shared-kernel`：跨服务最小共享契约（零框架依赖）。
- **存储与同步**：
  - **PostgreSQL 16**（三服务独立分库分账号：`core_db`、`ingestion_db`、`query_db`；Flyway 迁移 + MyBatis）。
  - **Redis 8**（双实例隔离：`6379` AOF 持久化存会话，`6380` LRU 无持久化存可丢弃缓存）。
  - **Neo4j 5.26 Community**（`dev` 分支 `ADR-005` 可选派生图投影，用于加速多跳合作网络与最短路径，**PG 仍为唯一事实权威**）。
  - **Outbox / Inbox** 跨服务异步事件同步 + 发布水位（generation）校验。
- **CI/CD 与部署**：GitHub Actions（7 个独立 CI Job）+ 手动审批触发 `cd-deploy`（`workflow_dispatch` + `confirm_deploy=DEPLOY`）+ systemd / Nginx 部署脚本。

### 2.2 外部 4 页 PDF 技术方案全项追踪对照表（逐项对齐 WBS 任务单）

| PDF 章节与核心条目 | 与现有基线差异 | 采纳结论与对应 WBS 任务单 |
| --- | --- | --- |
| **一、华为云 `ac9.8xlarge.2` (32C64G + 200G `/data` SSD) + 同可用区发压机 `c7.xlarge.2` (4C8G `k6`)** | 尚未上线；`ops/deploy` 默认未绑 `/data` 盘 | **已列入待办（`T3-06`、`T5-06`）**：最后两周启用高配主服（挂载 `/data`）+ 同可用区私网独立发压机 |
| **二、甲骨文 ARM64 开发机 + 跨架构迁移约束（严禁拷二进制目录，走 `pg_dump` + Zstd Parquet 10 分片即传即删）** | 当前仅本地开发，缺 Parquet 分片流式导入工具 | **已列入待办（`T2-04`、`T5-06`）**：落地 10 分片 Zstd Parquet 流式导入即删脚本，严格遵守跨架构只传 `pg_dump` 与 Parquet |
| **三.1 & 三.2 Nginx + 三服务隔离 + PG (`core_db`/`ingestion_db` 分库分账号) + ACID + Outbox** | 已在 `main` 基线完整实现 | **基线已有（`T1-01`～`T2-01` 回归核验）** |
| **三.3 外存列式图数据库 Kùzu（CSR 边表 + BM25 + HNSW 向量 + 外链前缀压缩 + 多跳引用按被引用度 Top-K 截断 + `SHORTEST`）** | 仓库已实现 `PG query_db + Neo4j 5.26`（`ADR-005`），无 Kùzu 代码 | **拆分为两部分处理**：<br>① **多跳引用每跳按被引用度 Top-K 截断 + 外链前缀压缩** → **已列入待办（`T2-03`）**；<br>② **Kùzu 替代 PG/Neo4j + HNSW** → **列为可选架构预研项（默认保底沿用已通过 CI 的 `PG + Neo4j`，避免推倒重写风险；若团队决定上 Kùzu 需单独开 Spike 分支）** |
| **三.4 Outbox/Inbox 水位核验 + 零停机全量投影重建（蓝绿代际切换）** | 已有 `gen0001` 蓝绿代际表，但并发写入下重建缺重试 | **已列入待办（`T3-02`）**：补齐并发修订跳变重试 + 后台新代际（`qry_generation`）构建完原子切换，读请求零中断 |
| **三.5 进程内 L1 缓存 + 双 Redis (6379/6380) + 亿级布隆过滤器 (~120MB) + 版本化游标分页 + HTTP 302** | 已有双 Redis 与 302；缺 Caffeine L1、Redis 布隆与游标分页 | **已全部列入待办**：进程内 Caffeine L1 + 版本化游标分页（`T3-02`）、Redis 布隆/负缓存防无效 ID 穿透（`T2-03`） |
| **三.6 10 GB S3 兼容私有桶（经 Core 鉴权代理隔离 `/proofs/` 证明附件与 `/backups/` 对齐 Outbox 水位异地备份）** | 当前 `core` 存本地磁盘目录，备份仅落本地盘 | **已列入待办（`T1-04`、`T5-06`）**：`core` 抽象本地/S3（兼容甲骨文 S3 / 华为云 OBS / MinIO）存储端口代理 `/proofs/`；`pg-backup.sh` 增加对齐 Outbox 水位上传 `/backups/` 及异地恢复演练 |
| **三.7 RapidOCR (`PP-OCRv4` ONNX 识别工作证+基金批文) + Ollama (`Qwen2.5-7B` 同名消歧+领域热点时序总结)** | 当前纯人工审核且无 LLM 摘要/消歧 | **已全部列入待办**：`RapidOCR` 工作证+基金批文离线预提取（`T1-04`）；`Ollama / OpenAI 兼容端点` 同名学者消歧建议与热点时序总结（`T2-05`、`T3-03`，部署于独立节点或低峰运行，不占高配压测内存） |
| **三.8 QQ 邮箱 SMTP (`smtp.qq.com:465` SSL) + `SMTP_ENABLED=false` 压测 Mock 开关** | 当前仅有站内信通知 | **已列入待办（`T1-02`、`T1-06`）** |
| **三.9 Prometheus + Grafana + Alertmanager（延迟/水位/毒事件/越权拒绝突增邮件告警）+ CodeArts 交付规范** | 缺监控编排与越权突增告警规则 | **已列入待办（`T3-04`、`T5-05`）**：补齐含“401/403 越权拒绝突增”在内的告警规则并对齐 CodeArts / `AGENTS.md` / $\ge 80\%$ 覆盖率 |
| **四、双引擎 3 项约束（禁止 Query 反写权威库、跨架构逻辑+Parquet 衔接、64G 内存向读/图引擎倾斜）** | 权限已分离；内存配额待按 64G 模板落盘 | **已列入待办（`T5-05`、`T5-06`）**：64G 机器上 PG `shared_buffers` 收敛在 `8 GiB`，将 `26 GiB` 倾斜给图/检索缓冲池、`14 GiB` 给双 Redis |

### 2.3 服务器部署策略与 500 万规模 / 500 并发性能攻坚方案

- **部署节奏（2026-12-04 确认）**：前期在本地环境与 GitHub Actions CI 完成全部高并发架构改造与 10 万～100 万级预演；**最后两周**启用高配服务器（主力业务机 + 同可用区独立发压机）完成 **500 万去重成果规模、500 并发、P95 分位延迟与错误率 $<0.1\%$** 终极验收。
- **代码库现有 6 大高并发瓶颈（实测 `reports/perf/20261017-201805/load-100vu.json` 在 100 万 + 100 VU 下曾出现 75% 失败率、`p50=5012ms`、`analytics` 0% 成功）及必做改造**：
  1. **连接池与线程欠配**：当前 `query` Hikari 仅 `16`、`core` 仅 `12`、Redis Lettuce `16`、Tomcat 默认 `200` 线程 → 必须环境变量化，高配压测期放开至 Tomcat `600+`、Hikari `64–96`（配合 PG `max_connections=300`）、Lettuce `64`、Nginx `upstream keepalive 128` 与 `ulimit -n 65535`。
  2. **公开水位屏障 RPC 放大（`PublicBarrierGuard`）**：当前每次公开查询都同步查 1 次本地库 + 发 1 次跨进程 HTTP 到 `core` → `core` 端水位改读内存原子快照（0 SQL），`query` 端引入 **In-flight Singleflight 请求合并**（同一毫秒并发请求共享同一次飞途屏障校验，既满足零过期缓存的严格撤权线性化，又消除 500 倍内部 HTTP 风暴）。
  3. **500 万级统计与高频检索缓存防击穿**：`AnalyticsService` 实时聚合在百万级必超时 → 引入**预聚合表/增量物化 + 带 `(generation, publishedRevision, dataNature)` 版本前缀的 Redis 缓存 + Singleflight 互斥回源**；高频检索与 `COUNT(*)` 补齐覆盖索引与版本化缓存；详情接口增加版本化负缓存/布隆过滤器防 404 穿透。
  4. **500 万数据与图谱高速灌库**：放弃逐条/小批（500 条/批需跑 1 万批）写入，改用 PostgreSQL `COPY` 流式灌库 + Neo4j 大批 `UNWIND` / `neo4j-admin database import` 离线高速建图。
  5. **压测器连接池与独立发压机**：升级 `tests/perf/load.mjs` 的 `undici.Agent` 连接池上限并提供 `k6` 脚本，压测期采用**同可用区独立发压机**走私网压测，杜绝本机抢占 CPU 与端口池。
  6. **P95 硬性验收目标**（具体数值与 2026-11-11 定稿 SRS V2.1 最终对齐）：500 万规模 + 500 并发稳定段下，错误率 $<0.1\%$，详情/缓存命中检索 P95 $\le 200\text{ms}$、常规复合检索与统计概览 P95 $\le 500\text{ms}$、有界合作网络与最短路径（$\le 6$ 跳）P95 $\le 1000\text{ms}$。

| 组件 | 8C 16 GiB 联调参考配额 | 高配压测机（如 32C 64 GiB + 独立发压机）说明 |
| --- | --- | --- |
| PostgreSQL 16（三库） | 3.5 GiB | `shared_buffers` 16–24 GiB，`max_connections=300`，承载 500 万权威与投影表 |
| Neo4j 5.26（启用图路由） | 2.5 GiB | heap `8–12 GiB` + pagecache `12–16 GiB`，全内存缓存千万级合作边与学者节点 |
| 双 Redis（6379 + 6380） | 1.0 GiB | `6380` 扩容至 `8–12 GiB`，承载版本化查询/统计缓存与防穿透结构 |
| 三 Java 服务（Core/Ingestion/Query） | 5.0 GiB | Query 分配 `6–8 GiB`、Core `4–6 GiB`，支撑 500 并发工作线程与 L1 缓存 |
| Nginx + Prometheus/Grafana + OS 页缓存 | 4.0 GiB | 预留 `8 GiB+` 内核页缓存防 OOM；独立 `4C 8G` 发压机内网运行 `k6`/`load.mjs` |

---

## 三、 待做事项与分工清单（Roadmap）

### P0：基线对齐与本地开发打通（本周优先）
1. **本地开发与测试跑通**：团队成员拉取 `main` 分支后，配置本地 JDK 21 / Docker Compose，跑通 `./mvnw -B verify` 与 `frontend` 构建测试。
2. **定稿原件核验**：取回 2026-11-11《软件系统分析与设计.zip》原件，核对 SRS V2.1（69 条 AC，特别是 NF 性能与 P95 条款）并列出缺口 Issue。

### P1：核心功能完善、500 并发架构改造与视觉升级（按模块并行）
3. **前端 Perplexity 风格落地与请求防抖（成员 4、5）**：
   - 按 `DESIGN.md` 完成 27 个页面与 10 个组件改版；
   - 检索联想与筛选增加防抖 + `AbortController` 取消在途旧请求，减少无效并发冲击。
4. **后端 69 AC 补齐 + 屏障减负与缓存防穿透（成员 1、2）**：
   - 补齐 `core-service` 业务边界、异步 SMTP 回执（`SMTP_ENABLED=false` 开关）与详情防穿透；
   - `core` 公开水位端点改内存原子读；准备 500 万级标准化分片 `COPY`/Parquet 高速导入脚本。
5. **500 万查询/图谱性能优化与 500 并发压测套件（成员 3）**：
   - 落地 `PublicBarrierGuard` Singleflight 合并、`Analytics/Search` 版本化缓存与预聚合、投影重建并发重试；
   - 升级 `load.mjs`（`undici` 连接池）与 `k6` 脚本支持 `--vus=500 --maxId=5000000` 及 P95 自动门禁断言。

### P2：最后两周高配服务器上线与 500 万 / 500 并发终验（收尾阶段）
6. **高配服务器 + 独立发压机初始化与 CD 上线（成员 5）**：调优 Linux/Nginx/PG/JVM 500 并发参数，跑通 `cd-deploy` 与 Grafana 实时监控。
7. **500 万规模 + 500 并发全量压测（全员协同，成员 3 主导）**：完成 500 万数据灌库与 Neo4j 建图，输出 PG vs Neo4j P50/P95/P99、RPS、错误率正式报告并完成备份恢复演练。
8. **智能辅助扩展（按余力推进）**：评估接入 RapidOCR 辅助审核与外部 LLM API 消歧/热点总结。
