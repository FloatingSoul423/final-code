# CognitaNexus 5 人精细化分工（WBS 任务单）与四阶段验收手册

> 适用仓库：`https://github.com/FloatingSoul423/final-code.git`（`main` 分支）｜更新日期：2026-12-04  
> 配套规范：[DESIGN.md](../DESIGN.md) ｜ [PARALLEL_COLLABORATION_SPEC.md](PARALLEL_COLLABORATION_SPEC.md) ｜ [TECH_PLAN_AND_TODO.md](TECH_PLAN_AND_TODO.md)

---

## 0. 代码库当前真实基线（开工前必读，防撞号、防重复造轮子）

| 维度 | 当前 `main` 真实状态 | 并行开发硬性约束 |
| --- | --- | --- |
| **后端单测与门禁** | 共 **927** 个单测（`shared-kernel` 14 / `core` 586 / `ingestion` 167 / `query` 160），JaCoCo 行覆盖率门禁 $\ge 80\%$，Spotless 格式检查开启 | 任何 PR 必须本地先过 `./mvnw -B verify`，禁止 `@Disabled` 或调低覆盖率 |
| **Flyway 最新版本** | `core-service`：**`V23`**（`V23__paper_abstract_hydration.sql`）<br>`ingestion-service`：**`V10`**（`V10__wikidata_patent_adapter_kind.sql`）<br>`query-service`：**`V7`**（`V7__graph_projection_checkpoint.sql`） | **严禁改旧 SQL**；新增迁移分别从 **`core V24`、`ingestion V11`、`query V8`** 起编，提 PR 前先 `rebase main` 核对序号 |
| **数据库/跨服务 IT** | 共 **11** 个 `*IT.java`（`core` 6 个 + `query` 5 个，含 `Neo4jSchemaIT`、`GraphProjectionSyncIT`、`NetworkGraphQueryIT`），强校验测试库端口 `:55432/` | 跑 IT 统一用隔离测试库（`55432` / `16379` / `17687`），严禁连共享/生产库 |
| **前端资产** | **27** 个 `views/*.vue` + **10** 个 `components/*.vue` + `styles.css`（1533 行）+ `tests/citationView.test.ts`（11 用例） | 成员 4 与成员 5 按下方**逐文件归属表**严格隔离，共用 `--cn-*` CSS 变量 |
| **端到端验收脚本** | `tests/api/` 下 **31** 个 `smoke-*/verify-*` 脚本；`tests/ui/` 下 **9** 个 `.mjs` 巡检脚本；`tests/perf/` 下造数与 `load.mjs` | 改接口必跑对应 `smoke-*`；改页面 DOM 必同步更新 `tests/ui/*.mjs` |
| **已记录待修痛点** | ① 持续写入期全量投影重建因 revision 变动直接放弃且无重试（见 `tests/api/ACCEPTANCE.md`）<br>② 治理改判（rebase）生成的承接候选沿用旧 `created_at`，沉在 2.9 万条队尾不可见 | 已分别拆入下方 **`T3-02`** 与 **`T2-02` + `T5-03`** 定向解决 |

---

## 一、 全局文件独占归属矩阵（0 重叠、0 遗漏）

### 1.1 后端 35 个 Controller 与运维目录归属

| 负责人 | 独占模块 / 包路径 | 包含的具体 Controller（共 35 个） | Flyway 号段 |
| --- | --- | --- | --- |
| **成员 1** | `core-service`：`identity`、`portal`、`notification` | `AuthController`、`AccountClosureController`、`AdminAccountController`、`AdminClosureController`、`InternalMaintenanceController`、`AccountController`、`AccountDataController`、`AdminPortalController`、`ScholarProfileController`、`SubmissionController`、`NotificationController`、`AdminAnnouncementController`（12 个） | `core` `V24`（若与成员 2 并发，双数归成员 1 或按 rebase 先后递增） |
| **成员 2** | `core-service`：`catalog`、`governance`、`integrity`、`taxonomy`<br>+ `ingestion-service` 全模块 | `AdminCatalogController`、`AdminCitationController`、`InternalController`、`PublicCatalogController`、`PublicCitationController`、`PublicCitationExportController`、`PublicCitationNetworkController`、`PublicRelatedController`、`ScholarFavoriteController`、`GovernanceController`、`PublicCorrectionController`、`AdminIntegrityController`、`AdminTaxonomyController` + `AdminIngestionController`（14 个 + 各服务 `PlatformErrorController` 保持不动） | `core` `V25+`<br>`ingestion` `V11+` |
| **成员 3** | `query-service` 全模块<br>+ `ops/perf/`、`tests/perf/`、`ops/seed/` | `PublicSearchController`、`PublicAnalyticsController`、`PublicNetworkController`、`PublicConsistencyController`、`InboxController`、`MaintenanceController`（6 个业务 Controller + `graph` 包全部类） | `query` `V8+` |

### 1.2 前端 27 个 View + 10 个 Component 逐文件归属

| 负责人 | 全局与公共组件（10 个） | 页面视图 Views（27 个） | 测试与运维目录 |
| --- | --- | --- | --- |
| **成员 4**<br>（前端 A：骨架 + 公共端 + 个人中心） | `styles.css`、`App.vue`、`router/`<br>组件 10 个全责维护：`AsyncBlock.vue`、`BarList.vue`、`CitationNetworkPanel.vue`、`CitationTrend.vue`、`CoauthorGraph.vue`、`NatureBadge.vue`、`Pager.vue`、`ScholarProfileEditor.vue`、`SearchSuggest.vue`、`YearTrend.vue` | **公共检索与图谱 8 页**：`HomeView.vue`、`SearchView.vue`、`AchievementDetailView.vue`、`ScholarDetailView.vue`、`NetworkView.vue`、`HotspotView.vue`、`TopicInsightView.vue`、`OrganizationView.vue`<br>**登录与个人门户 5 页**：`LoginView.vue`、`RegisterView.vue`、`PortalView.vue`、`FavoritesView.vue`、`NotificationsView.vue`（合计 **13 页**） | `frontend/tests/`（前端单测） |
| **成员 5**<br>（前端 B：投稿设置 + 管理后台 + QA/DevOps） | 仅按 Props 调用组件；若需改组件 Props 提最小 PR 由成员 4 秒审 | **设置与投稿 4 页**：`AccountSettingsView.vue`、`PortalSubmissionsView.vue`、`PortalContributionsView.vue`、`NotFoundView.vue`<br>**治理与运维后台 10 页**：`GovernanceView.vue`、`ReviewView.vue`、`RelationReviewView.vue`、`SubmissionQueueView.vue`、`IngestionView.vue`、`CitationOpsView.vue`、`AuditView.vue`、`OpsView.vue`、`AnnouncementView.vue`、`TodosView.vue`（合计 **14 页**） | `tests/ui/`、`docs/course/`、`.github/workflows/`、`ops/deploy/`、`ops/compose/` |

---

## 二、 5 人精细化 WBS 任务单（共 30 张，每人固定 6 张）

> 阶段代号：**S1** = 阶段 1（基线与骨架）｜**S2** = 阶段 2（功能与视觉并行开发）｜**S3** = 阶段 3（高配机上云与百万级压测）｜**S4** = 阶段 4（回归、容灾演练与终验交付）

---

### 成员 1：后端 A（身份认证、学者门户、异步邮件通知、OCR 辅助）— 负责人：`待填`

| 任务单 | 阶段 | 分支名建议 | 精确改动路径与实施细则 | 完成判据（可执行验收） |
| --- | --- | --- | --- | --- |
| **T1-01** | S1 | `docs/core-portal-audit` | 配置本机 JDK 21 + Docker 测试库；逐一核对 `identity`、`portal`、`notification` 下 12 个 Controller 与 69 AC（注册/登录节流、CSRF、认领并发、投稿发布确认、公告归档）的现有覆盖情况，输出缺口小表给成员 5 汇总。 | `./mvnw -B -pl services/core-service test` 全绿；提交核对清单。 |
| **T1-02** | S2 | `feat/core-smtp-notify` | **异步认领/投稿审核邮件回执闭环**：<br>1. 在 `core-service` 引入 `spring-boot-starter-mail`，新增配置项 `cn.mail.enabled`（映射环境变量 `SMTP_ENABLED`，默认 `false` 防压测频控）与 QQ/通用 SMTP SSL (`465`) 参数；<br>2. 新增 `V24__notification_email_delivery.sql` 记录邮件投递状态（`PENDING/SENT/FAILED/MOCKED`、重试次数、最后错误）；<br>3. 在 `AdminPortalController` 认领裁决与投稿审核事务提交后异步投递回执邮件（`SMTP_ENABLED=false` 时落盘 `MOCKED` 状态便于测试断言），不阻塞核心写事务。 | 新增单测覆盖成功/超时重试/`MOCKED` 三种路径；`ClaimConcurrencyIT` 与新增邮件投递 IT 通过。 |
| **T1-03** | S2 | `feat/core-auth-closure-guard` | **账号生命周期与对象级权限加固**：<br>核对 `AuthController`（登录失败限流 `V4`）、`AccountController`（改密 `V18`）、`AccountClosureController` / `AdminClosureController`（注销申请与清理 `V21`）及 `PortalEvidenceAccessTest`，补齐越权读取他人认领证明附件时统一返回 `403/404`（不泄露对象存在性）的边界用例。 | `PortalEvidenceAccessTest`、`CapabilitiesTest`、`smoke-account-password.py`、`verify-closure-sweep.py` 全通过。 |
| **T1-04** | S2 | `feat/core-s3-proofs-ocr` | **受控证明 S3 私有桶代理 + RapidOCR（工作证/基金批文）离线预提取**：<br>1. 将 `core` 认领证明存储抽象为“本地磁盘 / S3 兼容私有桶（甲骨文 S3 / 华为云 OBS / MinIO）”双实现，隔离 `/proofs/` 前缀并强制经 `core` 鉴权流式代理下载，严禁暴露对象存储直链；<br>2. 增加可开关的 `RapidOCR`（`PP-OCRv4` ONNX 纯 CPU 离线）预提取适配器，自动识别**工作证与基金批文**关键字段供 `ReviewView` 辅助核验，绝不自动确权。 | 单测覆盖 S3/本地切换、越权 403、OCR 开启/关闭/超时降级；与成员 5 对齐 `ReviewView` 字段。 |
| **T1-05** | S2 | `feat/core-500vu-barrier` | **500 并发 `core` 支撑与门户全链路回归**：<br>1. 将 `core` 侧公开水位屏障接口改读进程内原子水位快照（仅在写事务推进 `requiredPublicRevision`/撤权提交时刷新），实现 0 SQL 响应 `query` 水位核验；<br>2. 将 `core-service/application.yml` 的 Hikari（当前仅 `12`）、Tomcat 线程与 Lettuce 池参数环境变量化；<br>3. 跑通 `ClaimConcurrencyIT`、`smoke-portal*`、`smoke-claim-evidence.py`、`smoke-notifications.py`。 | `./mvnw -B -pl services/core-service -Pci -Dcn.it.skip=false verify` 0 失败；水位接口压测 P99 $<5\text{ms}$。 |
| **T1-06** | S3–S4 | `chore/prod-smtp-verify` | **上云联调**：在高配机配置真实 QQ 邮箱授权码（`smtp.qq.com:465` SSL）验证真实审核邮件收发；500 并发压测前确认切换 `SMTP_ENABLED=false`；配合终验演示“学者注册→提交认领证明→管理员审核→站内信+邮件双回执”完整闭环。 | 留存真实邮件回执脱敏截图与线上冒烟通过日志。 |

---

### 成员 2：后端 B（成果目录、引文、纠错治理、诚信审计 + `ingestion` 采集）— 负责人：`待填`

| 任务单 | 阶段 | 分支名建议 | 精确改动路径与实施细则 | 完成判据（可执行验收） |
| --- | --- | --- | --- | --- |
| **T2-01** | S1 | `docs/core-catalog-ingest-audit` | 配置本机 JDK 21 + 测试库；核对 `catalog`、`governance`、`integrity`、`taxonomy`（14 个 Controller）及 `ingestion-service`（`AdminIngestionController`、适配器 `V6`–`V10`）与 69 AC 的对应情况，反馈缺口给成员 5。 | `./mvnw -B -pl services/core-service,services/ingestion-service test` 全绿。 |
| **T2-02** | S2 | `fix/governance-rebased-filter` | **解决治理工作台改判（rebase）承接候选沉底痛点**：<br>1. 在 `GovernanceController` 候选列表接口新增排序参数 `sort=createdAt|updatedAt` 与布尔筛选 `rebasedOnly=true|false`（保持 `created_at` 原始发现时间不被篡改）；<br>2. 在 `GovernanceMapper` 补齐对应 SQL 与索引（必要时新增 `core` 迁移 `V25__candidate_updated_sort_idx.sql`），与成员 5 的 `GovernanceView.vue` 对齐查询参数。 | 新增 `GovernanceControllerTest` 用例；`smoke-merge-preview.sh`、`smoke-merge-aftermath.py`、`smoke-merge-visibility.py` 全绿。 |
| **T2-03** | S2 | `feat/catalog-bloom-citation-topk` | **Redis 布隆防穿透、多跳引用 Top-K 截断、外链前缀压缩与 302 下载**：<br>1. 在 Redis `6380` 接入论文 ID 布隆过滤器 / 版本化负缓存（防无效 ID 404 穿透）；<br>2. 在 `PublicCitationNetworkController` 多跳引用展开中按**被引用度做每跳 Top-K 截断**，防止高被引超级节点爆炸；核查外链公共前缀剥离/规范化与 `302` 零带宽重定向白名单；<br>3. 加固 BibTeX/GB7714/RIS 服务端导出与撤稿/更正告警。 | `PublicCitation*Test`、`IntegrityNoticeSchemaIT`、`SourceFieldWhitelistIT`、`smoke-citations.py`、`smoke-citation-network.py` 全通过。 |
| **T2-04** | S2 | `feat/ingestion-5m-parquet-copy` | **增量采集稳健性与 Zstd Parquet 10 分片即传即删高速导入**：<br>1. 核查 Crossref / OpenAlex / Wikidata 适配器（`V5`–`V10`）的 `429 Retry-After` 退避与熔断重试；<br>2. 编写标准化 **Zstd 压缩 Parquet 拆分为 10 分片、逐批流式导入即删临时分片**（控制临时磁盘峰值 $<10\text{GB}$）的高速灌库工具，支撑跨架构（ARM64→x86_64）与 **500 万规模**快速落库。 | `./mvnw -B -pl services/ingestion-service verify` 全绿；`smoke-ingestion.sh` 通过；单测覆盖分片断点与 `429` 退避。 |
| **T2-05** | S2 | `feat/governance-llm-disambig` | **多源消歧回归 + Ollama (`Qwen2.5-7B`) 同名学者智能消歧辅助**：<br>1. 跑通 `CoreSchemaInvariantsIT`、`SourceEvidenceConflictIT`、`SourceIntakeDisambiguationIT` 及 `smoke-corrections.py`、`smoke-redlines.py`；<br>2. 增加可开关的 `Ollama / OpenAI 兼容 API` 同名学者消歧建议客户端（部署于外部/甲骨文节点或低峰离线运行，不占主压测机内存，仅生成合并候选建议与理由，不直接自动确权）。 | 3 个 IT 与 3 个 smoke 0 失败；LLM 关闭或超时时消歧主流程 100% 正常可用。 |
| **T2-06** | S3–S4 | `chore/prod-ingest-reconcile` | **上云真实采集与六项口径对账**：在高配机运行真实公开源小批量增量采集与交接，导出并核对 `AGENTS.md §3.1` 要求的 6 个数字（原始抓取数、暂存数、入库/拒绝数、去重成果实体数、公开有效数、读投影可检索数），严格区分 `REAL` 与 500 万压测 `SIMULATED`。 | 输出真实采集与口径对账记录至 `reports/`。 |

---

### 成员 3：后端 C（`query` 500 万/500 并发性能优化、Neo4j 图投影、Prometheus 指标、P95 压测）— 负责人：`待填`

| 任务单 | 阶段 | 分支名建议 | 精确改动路径与实施细则 | 完成判据（可执行验收） |
| --- | --- | --- | --- | --- |
| **T3-01** | S1 | `docs/query-graph-baseline` | 本机拉起隔离测试基础设施（`ops/verify/test-infra-smoke.sh up` 或 `test-db.sh`），完整跑通 `query-service` 全部 160+ 单测与 5 个 IT（`ProjectionRecoveryIT`、`SearchSnapshotIT`、`Neo4jSchemaIT`、`GraphProjectionSyncIT`、`NetworkGraphQueryIT`）。 | 5 个 IT 全部 0 失败、0 跳过；输出本机运行耗时基线。 |
| **T3-02** | S2 | `fix/query-l1-cursor-barrier` | **500 万 + 500 并发读侧全套加速（Singleflight + L1/L2 缓存 + 版本化游标分页 + 蓝绿零停机重建）**：<br>1. `PublicBarrierGuard` 引入 **In-flight Singleflight 并发合并**；<br>2. 引入 **Caffeine 进程内 L1 缓存 + Redis `6380` 带水位版本前缀 L2 缓存** + 统计预聚合表（`query` `V8__analytics_summary_rollup.sql`）；<br>3. 检索列表在保留页码兼容的同时新增**版本化游标分页（Keyset Cursor Pagination）**，彻底消除深翻页 `OFFSET` 退化；<br>4. 完善后台新 `generation` 构建完原子切换的**蓝绿零停机投影重建**与并发跳变重试。 | 新增 Singleflight、游标分页与零中断切换单测；并发下 `smoke-projection-consistency.py` 通过；热查询 P95 $<30\text{ms}$。 |
| **T3-03** | S2 | `feat/query-neo4j-hotspot-llm` | **Neo4j 5.26 500 万高速建图 + 领域热点 Ollama 时序总结（+ 可选 Kùzu 预研评估）**：<br>1. 完善 `GraphBackfillService` / `GraphProjectionReconciler` 运维接口，编写 **500 万成果 / 千万合作边** CSV 离线高速建图脚本（确认 `query` 对 `core_db` 零写权限单向流约束）；<br>2. 在 `AnalyticsService` 领域热点洞察增加可选的 `Ollama (Qwen2.5-7B)` 离线/缓存时序趋势总结摘要（开关关闭时优雅隐藏）；<br>3. *（选做 Spike）* 若团队决定评估 Kùzu，单独在实验分支对比 CSR/BM25，不影响主线交付。 | `NetworkGraphParityTest`、`NetworkQueryRouterTest`、`GraphProjectionSyncIT`、`NetworkGraphQueryIT` 全绿。 |
| **T3-04** | S2 | `feat/observability-metrics` | **三服务 Prometheus 指标暴露（含越权拒绝计数）**：<br>接入 `micrometer-registry-prometheus`，暴露分位延迟（P50/P95/P99）、Hikari 等待数、Outbox/Inbox 水位滞后量、`GraphProjection` 滞后、**毒事件隔离计数**及 **`401/403` 越权拒绝计数器**（供 Alertmanager 触发突增告警）。 | 本地请求 `/actuator/prometheus` 可抓齐上述全部指标；与成员 5 Grafana/Alertmanager 对齐。 |
| **T3-05** | S2 | `feat/perf-500vu-suite` | **500 万容量造数与 500 并发 P95 压测套件升级**：<br>1. 升级 `tests/perf/load.mjs`：显式配置 `undici.Agent`（`connections: 1024`、keep-alive，消除发压端自身连接排队假慢），支持 `--vus=500 --maxId=5000000` 及 P95/错误率自动门禁断言，并提供等价 `k6` 脚本供独立发压机运行；<br>2. 扩展 `seed-core.sql` / `seed-query.sql` 支持分片快速生成 500 万条不重复标题分布数据，本机先完成 **10 万～100 万级**预演。 | 本机预演下各场景成功率 $>99.9\%$，`explain.sql` 全部命中索引（无意外全表顺序扫描）。 |
| **T3-06** | S3–S4 | `chore/perf-5m-500vu-benchmark` | **高配机 + 独立发压机：500 万规模 & 500 并发 & P95 终极压测**：<br>倒数第 2 周由独立发压机经内网向高配业务机发起 **500 万去重成果规模、100 → 300 → 500 并发阶梯压测**，对比 PG vs Neo4j 的 P50/P95/P99、RPS、错误率与 CPU/RAM/IOPS，按 `AGENTS.md §3.1` 归档权威报告至 `reports/perf/`。 | **500 万规模 + 500 并发稳定段硬门禁**：错误率 $<0.1\%$，详情/热检索 P95 $\le 200\text{ms}$，常规复合检索与统计 P95 $\le 500\text{ms}$，有界网络/最短路径 P95 $\le 1000\text{ms}$（与 SRS V2.1 最终阈值对齐）。 |

---

### 成员 4：前端 A（Perplexity 设计底座 + 10 个组件 + 13 个前台与门户核心页）— 负责人：`待填`

| 任务单 | 阶段 | 分支名建议 | 精确改动路径与实施细则 | 完成判据（可执行验收） |
| --- | --- | --- | --- | --- |
| **T4-01** | S1 | `feat/ui-perplexity-shell` | **落地 `DESIGN.md` 全局底座与导航骨架（S1 优先合入）**：<br>1. 重构 `frontend/src/styles.css`：写入 `--cn-*` 全套色彩/排版/圆角变量及 `.cn-panel`、`.cn-btn-primary/tonal/outline`、`.cn-table`、`.cn-badge--*` 通用类（兼容旧变量别名防止未改页面瞬间破版）；<br>2. 重构 `App.vue` 与 `router/`：实现 Perplexity 风格左侧安静窄栏（220–240px，分「发现 / 学者工作台 / 治理与运维」三组，窄屏折叠为抽屉）+ 右侧居中阅读画布。 | `npm run typecheck && npm run build && npm test` 全绿；桌面端（1440px）与窄屏（390px）布局无溢出。 |
| **T4-02** | S2 | `feat/ui-home-search` | **首页、检索结果流与高并发前端防抖改版**：<br>重构 `HomeView.vue`（20px 圆角 `1px` 细线大检索框 Composer）、`SearchView.vue`（分面胶囊、衬线文献条目、`search-max-offset: 10000` 深分页友好提示、批量勾选引文导出）及 `SearchSuggest.vue`（**增加 250ms 输入防抖 + `AbortController` 自动取消过期在途请求**，防止高频输入放大后端并发）、`Pager.vue`、`NatureBadge.vue`。 | 连续快速输入时旧请求被 `abort`，无乱序覆盖；检索筛选、分页、批量勾选正常；`citationView.test.ts` 通过。 |
| **T4-03** | S2 | `feat/ui-achievement-citation` | **成果详情、引文导出与引文网络组件改版**：<br>重构 `AchievementDetailView.vue`（衬线大标题、作者认领角标、撤稿红/更正橙告警条、等宽字体引文预览与一键复制/下载、302 原文外链按钮、相关成果推荐）及组件 `CitationNetworkPanel.vue`、`CitationTrend.vue`。 | 补充前端单测（覆盖新增格式化/交互纯函数）；撤稿与缺字段告警展示符合 `DESIGN.md` 语义色。 |
| **T4-04** | S2 | `feat/ui-scholar-network-insight` | **学者主页、合作网络图谱与三大统计洞察页改版**：<br>重构 `ScholarDetailView.vue`、`NetworkView.vue`（近白画布 + `#016a71` 焦点学者高亮 + 悬停共同合格论文提示 + 最短合作路径逐跳论文证据时间轴）、`HotspotView.vue`、`TopicInsightView.vue`、`OrganizationView.vue` 及图表组件 `CoauthorGraph.vue`、`BarList.vue`、`YearTrend.vue`。 | 图谱在大节点数（截断提示 `withinLimits`）下渲染不卡死；1–6 跳路径展示清晰；数字指标统一开启 `tabular-nums`。 |
| **T4-05** | S2 | `feat/ui-auth-personal-portal` | **登录注册与学者个人门户 5 页改版**：<br>重构 `LoginView.vue`、`RegisterView.vue`、`PortalView.vue`（认领搜索、上传证明附件、认领进度卡片）、`FavoritesView.vue`、`NotificationsView.vue`（站内信已读/归档 + 公告横幅）及组件 `ScholarProfileEditor.vue`、`AsyncBlock.vue`。 | 未登录访问受限门户正确引导登录；异步加载中/空态/错误重试态在 `AsyncBlock.vue` 全局统一。 |
| **T4-06** | S3–S4 | `fix/ui-public-polish` | **前台细节打磨与 500 万环境联调**：配合线上 500 万级数据，检查超长论文标题、百人合著折叠、高密度子图渲染性能与窄屏响应式细节，修复成员 5 UI 自动化巡检扫出的前台样式缺陷。 | `npm run build` 零警告；线上首屏与交互无白屏、无控制台未捕获异常。 |

---

### 成员 5：前端 B（14 个设置/后台页 + UI 自动化回归）+ PM/QA 69 AC 总控 + 监控与 CD 上线 — 负责人：`待填`

| 任务单 | 阶段 | 分支名建议 | 精确改动路径与实施细则 | 完成判据（可执行验收） |
| --- | --- | --- | --- | --- |
| **T5-01** | S1 | `docs/ac-69-traceability` | **定稿原件校验与 69 AC 追踪总表建立**：<br>1. 取回 2026-11-11《软件系统分析与设计.zip》原件，核对 `docs/course/课程定稿索引.md` 中的 4 个 SHA-256；<br>2. 重点核准 NF 性能条款（500 万规模、并发门槛、各接口精确 P95 指标），汇总编写 `docs/course/AC-69-TRACEABILITY.md`，在 GitHub 建 Issue 并设置 `main` 分支保护。 | SHA-256 核验记录真实可查；69 条 AC（含容量/并发/P95 条款）100% 明确对应验证脚本。 |
| **T5-02** | S2 | `feat/ui-settings-submissions` | **账号设置与投稿/成果认领管理 4 页改版**：<br>使用 `DESIGN.md` 第 6 节约定的 `--cn-*` 与 `.cn-panel`/`.cn-table` 重构 `AccountSettingsView.vue`（改密、注销申请状态）、`PortalSubmissionsView.vue`（多步投稿表单与草稿/审核态）、`PortalContributionsView.vue`、`NotFoundView.vue`。 | 表单校验、注销二次确认、投稿提交流程顺畅；`npm run typecheck && npm run build` 全绿。 |
| **T5-03** | S2 | `feat/ui-governance-review` | **治理与审核工作台 5 页改版（对接后端修复项）**：<br>重构 `GovernanceView.vue`（**新增“按最近更新 `updatedAt` 排序”与“仅看改判承接候选 `rebasedOnly`”开关**，对接 `T2-02`；保留合并预览对比面板）、`ReviewView.vue`（展示认领证明预览 + **对接 `T1-04` 的 OCR 预提取参考字段**）、`RelationReviewView.vue`、`SubmissionQueueView.vue`、`TodosView.vue`。 | 治理改判后承接候选一键筛出可见；认领审核支持填写通过/驳回理由并触发回执。 |
| **T5-04** | S2 | `feat/ui-ops-audit-admin` | **采集、引文、审计与系统运维 5 页改版**：<br>重构 `IngestionView.vue`（数据源启停、任务进度、退避倒计时、对接 `T2-04` 批量文件导入入口）、`CitationOpsView.vue`、`AuditView.vue`（`1px` 细线审计检索宽表，`1280px` 容器）、`OpsView.vue`（**对接 `T3-02`/`T3-03` 展示 Outbox/Inbox 水位、投影重建重试状态、Neo4j 图回填与对账面板**）、`AnnouncementView.vue`。 | 管理端全部页面对非管理员账号严格受服务端鉴权与路由守卫保护，无死链、无孤儿页。 |
| **T5-05** | S2 | `chore/ui-tests-and-grafana` | **UI 自动化回归 + Prometheus/Grafana/Alertmanager 告警 + CodeArts 交付对齐**：<br>1. 更新 `tests/ui/` 下 9 个脚本适配 Perplexity 新界面；<br>2. 新增 `ops/monitoring/`（Prometheus + Grafana 分位延迟/水位/毒事件看板 + **Alertmanager 针对延迟超标/水位滞后/`401/403` 越权拒绝突增触发邮件告警**）；<br>3. 准备 64G 高配机内存倾斜模板（PG `shared_buffers` `8G`、图/检索缓冲 `26G`、双 Redis `14G`）并对齐华为云 CodeArts / SDD 过程记录。 | 本地整栈下 `audit-site.mjs` 与 `audit-controls.mjs` 0 失败；模拟 `403` 突增可触发 Alertmanager 告警路由。 |
| **T5-06** | S3–S4 | `chore/final-cloud-release` | **高配主服（挂载 `/data`）+ 独立发压机部署 + S3 `/backups/` 异地容灾演练与终稿打包**：<br>1. 初始化高配主服（极速 SSD 挂载 `/data` 存库与索引，遵守跨架构只传 `pg_dump` 与 Parquet 约束）与同可用区独立发压机，跑通 `cd-deploy`；<br>2. 扩展 `pg-backup.sh` 定时将**对齐 Outbox 水位的 PG 逻辑备份上传至 S3 私有桶 `/backups/`**，并执行跨环境异地恢复闭环演练；<br>3. 汇总 69 AC 终验结果、CodeArts/AI 使用声明与最终提交归档包。 | `cd-deploy` 全绿且外网冒烟全 200；S3 异地备份恢复行数 100% 对齐；`ops/verify/security-scan.sh` 0 告警。 |

---

## 三、 四阶段分人验收清单（每个阶段结束时逐人交账）

### 阶段 1（S1）：基线对齐与骨架冻结（第 1 周前半｜纯本地）

| 成员 | 本阶段必须交付的具体产物 | 验收命令 / 判据 |
| --- | --- | --- |
| **成员 1** | 本机 JDK 21 环境就绪；`identity/portal/notification` 12 个 Controller 的 AC 核查小表 (`T1-01`) | `./mvnw -B -pl services/core-service test` → `BUILD SUCCESS` |
| **成员 2** | 本机 JDK 21 环境就绪；`catalog/governance/integrity/taxonomy` + `ingestion` 的 AC 核查小表 (`T2-01`) | `./mvnw -B -pl services/ingestion-service test` → `BUILD SUCCESS` |
| **成员 3** | 隔离测试库（`55432`/`16379`/`17687`）拉起并跑通 `query-service` 全部 5 个 `*IT` (`T3-01`) | `./mvnw -B -pl services/query-service -Pci -Dcn.it.skip=false verify` → 0 失败 |
| **成员 4** | 合入 `styles.css`（`--cn-*` tokens）+ `App.vue` Perplexity 左侧窄栏骨架 PR (`T4-01`) | `cd frontend && npm run typecheck && npm run build && npm test` → 全绿 |
| **成员 5** | 原件 ZIP SHA-256 核对结论 + `docs/course/AC-69-TRACEABILITY.md`（锁定 SRS V2.1 的 P95/并发精确数值）(`T5-01`) | GitHub Actions `ci.yml` 7 个 Job 在 `main` 分支全部绿灯 |

---

### 阶段 2（S2）：功能补齐、500 并发架构改造与 27 页改版（第 1 周后半 ～ 倒数第 3 周｜本地 + CI）

| 成员 | 本阶段必须交付的具体产物 | 验收命令 / 判据 |
| --- | --- | --- |
| **成员 1** | 异步 SMTP 回执（`V24`）+ `core` 公开水位内存快照（0 SQL）+ 连接池环境变量化 + OCR 预提取 (`T1-02`～`T1-05`) | `core` 覆盖率 $\ge 80\%$；`ClaimConcurrencyIT` 及 `smoke-portal*` 全过；水位接口 P99 $<5\text{ms}$ |
| **成员 2** | 治理改判筛选修复 + 详情接口防 404 穿透缓存 + 500 万级分片 `COPY`/Parquet 高速导入工具 (`T2-02`～`T2-05`) | `core` & `ingestion` 覆盖率 $\ge 80\%$；3 个多源/消歧 IT 与 `smoke-merge-*`/`smoke-ingestion.sh` 全过 |
| **成员 3** | `PublicBarrierGuard` Singleflight 合并 + 统计预聚合/版本化缓存（`V8`）+ 500 万高速建图脚本 + `load.mjs`/`k6` 500 VU 套件 (`T3-02`～`T3-05`) | 本机预演成功率 $>99.9\%$；`explain.sql` 全走索引；`/actuator/prometheus` 暴露 P95 与连接池指标 |
| **成员 4** | 10 个组件（含 `SearchSuggest` 防抖+`AbortController`）+ 13 个前台与门户核心页完成 Perplexity 升级 (`T4-02`～`T4-05`) | 13 个页面空态/错误态/深分页提示完备；`npm run typecheck && npm run build && npm test` 全绿 |
| **成员 5** | 14 个设置与后台页升级 + `tests/ui/*.mjs` 9 脚本全绿 + Grafana P95 看板与 Nginx/PG/OS 500 并发配置模板 (`T5-02`～`T5-05`) | 本地整栈下 `audit-site.mjs`、`audit-controls.mjs`、`bash tests/api/run-all.sh` 全通过 |

---

### 阶段 3（S3）：高配服务器 + 独立发压机部署与 **500 万规模 / 500 并发 / P95** 验收（倒数第 2 周）

| 成员 | 本阶段必须交付的具体产物 | 验收命令 / 判据 |
| --- | --- | --- |
| **成员 1** | 线上真实 QQ SMTP 审核回执验证（验证后切回 `SMTP_ENABLED=false` 进入压测）(`T1-06` 前半) | 真实邮箱收到回执；500 并发压测期 `core` 屏障接口零超时、零连接池饥饿 |
| **成员 2** | 协助执行 500 万分片高速灌库 + 线上真实公开源增量采集与治理积压清理 (`T2-06` 前半) | 500 万落库无 OOM；真实源增量抓取零死循环，详情 404 攻击不打穿数据库 |
| **成员 3** | 独立发压机执行 **500 万去重成果 + 100/300/500 并发阶梯压测**，产出 PG vs Neo4j 权威对比报告 (`T3-06`) | **500 万 + 500 并发稳定段**：错误率 $<0.1\%$，热检索/详情 P95 $\le 200\text{ms}$，常规检索/统计 P95 $\le 500\text{ms}$，有界网络/路径 P95 $\le 1000\text{ms}$ |
| **成员 4** | 500 万真实库下前台检索、百人合著、高密度合作网络子图与引文导出线上体验调优 (`T4-06` 前半) | 线上 500 万库下检索页、详情页、网络页首屏与交互流畅无卡死 |
| **成员 5** | 高配主服 + 独立发压机初始化、应用 500 并发内核/Nginx/PG 参数、`cd-deploy` 全绿上线与 Grafana 监控 (`T5-06` 前半) | `cd-deploy` 绿灯；外网冒烟三项全 `200`；Grafana 完整记录 500 并发期 P95 与资源水位 |

---

### 阶段 4（S4）：500 万级容灾恢复演练、69 AC 终验与课程交付归档（最后 1 周）

| 成员 | 本阶段必须交付的具体产物 | 验收命令 / 判据 |
| --- | --- | --- |
| **成员 1** | 学者门户“注册→认领→审核→回执→注销”答辩演示数据与脚本 (`T1-06` 后半) | 现场演示零报错，权限隔离反例（越权 403/404）可随时演示 |
| **成员 2** | `REAL / SIMULATED / MIXED` 六项数据质量口径终盘对账单 (`T2-06` 后半) | 六个统计口径前后闭合，严格区分真实收录与 500 万 `SIMULATED` 容量压测数据 |
| **成员 3** | Neo4j 故障降级演练（停 Neo4j 验证 500 万库下查询无缝回退 PG、恢复后水位追平）(`T3-06` 收尾) | 故障注入期间 `/public/network/*` 不出脏数据，恢复后对账 `0 diff` |
| **成员 4** | 全站最新高分辨率演示截图（配合 `shoot-pages.mjs`）与前端构建终检 (`T4-06` 后半) | 全站无旧风格残留、无断链、无控制台报错 |
| **成员 5** | 500 万级备份恢复演练归档（记录 RTO）+ `AC-69-TRACEABILITY.md` 终验闭环 + 安全扫描与提交包打包 (`T5-06` 后半) | `bash ops/verify/security-scan.sh` 0 告警；备份恢复表行数 100% 一致；课程提交包复查可正常打开 |
