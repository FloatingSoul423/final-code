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

### 2.2 对外部 PDF 技术方案的评估与取舍

| 外部 PDF 建议 | 与 `dev` 现状差异 | 本项目采纳结论 |
| --- | --- | --- |
| **用 Kùzu 替代 `query_db` + ES** | `dev` 已完成 `PG query_db + Neo4j 5.26` 且有真实集成测试与水位对账 | **暂不替换**：主线沿用 `PG + Neo4j` 保证交付确定性；Kùzu 仅可作为后续独立性能对比实验 |
| **32C 64G 华为云 + 甲骨文 ARM64 双云方案** | 当前实际可用为 **华为云 8C 16 GiB / 100G SSD / 10M** | **按 8C 16G 缩容落地**：见下节内存配额，暂不跨云部署 |
| **Ollama (Qwen2.5-7B) 本地运行** | 16 GiB 内存需同时承载 PG + Neo4j + 双 Redis + 3 个 JVM | **不在主服跑 7B 模型**：避免 OOM，如做消歧/总结优先调用外部 API 或独立算力 |
| **RapidOCR 辅助工作证审核** | `core-service` 当前为人工审核闭环（`ADR-002`） | **列为 P2 增强项**：作为辅助预填，不替代人工裁决 |
| **QQ 邮箱 SMTP 审核回执 + 压测开关** | 当前仅有站内通知（`ADR-003`） | **采纳（P1）**：新增异步邮件回执并保留 `SMTP_ENABLED=false` 开关 |
| **Prometheus + Grafana + Alertmanager** | 当前有 Actuator 与部署日志，缺少可视化告警面板 | **采纳（P1）**：补齐采集延迟、Inbox 滞后、错误率监控面板 |
| **Zstd Parquet 大规模导入** | 当前主要走脚本/API 批量写入 | **按需采纳（P1）**：用于 100 万–500 万压测数据快速灌库 |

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
