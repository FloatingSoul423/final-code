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

### 2.3 华为云 8 核 16 GiB 服务器资源配额建议

| 组件 | 内存上限建议 | 说明 |
| --- | --- | --- |
| PostgreSQL 16（三库） | 3.5 GiB | `shared_buffers` 约 `2 GiB`，保证 `core/ingestion/query` 稳定写入与索引 |
| Neo4j 5.26（可选启用） | 2.5 GiB | heap `1 GiB` + pagecache `1.5 GiB`；压测关闭图库时可释放 |
| 双 Redis（6379 + 6380） | 1.0 GiB | 会话 `256 MiB` + 缓存 `maxmemory 512 MiB` |
| 三 Java 服务（Core/Ingestion/Query） | 5.0 GiB | Core `2G` + Query `2G` + Ingestion `1G`（开启 `-XX:MaxRAMPercentage`） |
| Nginx + Prometheus/Grafana + OS 页缓存 | 4.0 GiB | 留足内核页缓存防止 OOM Killer 误杀 |

---

## 三、 待做事项与分工清单（Roadmap）

### P0：基线打通与合并（本周优先）
1. **PR 合并准备**：将 `docs/design-system`（`DESIGN.md`）与 `docs/tech-plan-and-todo`（本文档）合入 `dev`。
2. **服务器初始化与 CD 打通（华为云 `121.37.68.105`）**：
   - 使用一次 `root` 权限执行 `ops/deploy/install-server.sh`（装 JDK 21、PG 16、Redis、Nginx）与 `ops/deploy/install-web-sync.sh buaa`（放行前端自动同步）。
   - 在 `FloatingSoul423/final-code` 配置 `CN_SSH_HOST`、`CN_SSH_USER`、`CN_SSH_PORT`、`CN_SSH_KEY` 与 `production` Environment，跑通首次 `cd-deploy` 上线。
3. **定稿原件核验**：取回 2026-11-11《软件系统分析与设计.zip》原件，核对 SRS V2.1（69 条 AC）并列出缺口 Issue。

### P1：核心功能完善与视觉升级（按模块并行）
4. **前端 Perplexity 风格落地（1–2 人）**：
   - 按 `DESIGN.md` 更新 `frontend/src/styles.css` 与左侧窄导航骨架；
   - 优先改造首页/检索（`HomeView`、`SearchView`）、详情/引文（`AchievementDetailView`）、学者/网络（`ScholarDetailView`、`NetworkView`）及后台表格页；
   - 保证 `npm run typecheck && npm run build && npm test` 全绿。
5. **后端 69 AC 缺口补齐与邮件通知（1–2 人）**：
   - 补齐 `core-service` 认领/纠错/引文/权限边界与 `*IT` 集成测试；
   - 接入异步邮件回执通知（带 `SMTP_ENABLED` 开关）；
   - 完善 `ingestion-service` 真实学术源增量采集与限流退避。
6. **图查询评审、压测与可观测性（1–2 人）**：
   - 评审 `dev` 的 Neo4j 图投影并完成 PG vs Neo4j 对比压测（10 万 → 100 万数据，视 16G 机器能力评估极限并发）；
   - 部署 Prometheus + Grafana 监控面板并完成数据库备份恢复演练。

### P2：智能辅助与高阶扩展（视进度推进）
7. **OCR 辅助审核**：在 `core-service` 接入轻量 RapidOCR（ONNX）预提取认领证明字段。
8. **AI 消歧与热点总结**：通过外部 LLM API（或独立算力节点）做同名学者消歧与领域热点时序摘要。
