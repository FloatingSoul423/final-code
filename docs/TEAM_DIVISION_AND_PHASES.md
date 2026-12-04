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
| **T1-04** | S2 | `feat/core-claim-ocr-assist` | **认领证明附件 OCR 预提取辅助（可开关）**：<br>在 `portal` 证明材料上传/查询接口增加可选的离线 OCR/文本提取端口（默认提供轻量本地/正则提取实现并预留 RapidOCR ONNX HTTP/CLI 适配器，由 `cn.portal.ocr-assist.enabled` 控制），提取姓名/机构/证件号候选供管理员在 `ReviewView` 对照核验，**绝不自动改写审核结论**。 | 单测覆盖开启/关闭/识别超时降级（超时不影响上传与人工审核）；与成员 5 对齐 `ReviewView` 展示字段。 |
| **T1-05** | S2 | `test/core-portal-smoke` | **门户与通知全套集成及契约回归**：<br>跑通并修复 `ClaimConcurrencyIT`、`smoke-portal.py`、`smoke-portal-export.py`、`smoke-claim-evidence.py`、`smoke-submission.py`、`smoke-notifications.py`、`smoke-authz-matrix.py` 中的任何边界问题，保证 `core` 包级 JaCoCo 覆盖率 $\ge 80\%$。 | `./mvnw -B -pl services/core-service -Pci -Dcn.it.skip=false verify` 0 失败。 |
| **T1-06** | S3–S4 | `chore/prod-smtp-verify` | **上云联调**：在高配机配置真实 QQ 邮箱授权码验证一次真实审核邮件收发；压测前确认切换 `SMTP_ENABLED=false`；配合终验演示“学者注册→提交认领证明→管理员审核→站内信+邮件双回执”完整闭环。 | 留存真实邮件回执脱敏截图与线上冒烟通过日志。 |

---

### 成员 2：后端 B（成果目录、引文、纠错治理、诚信审计 + `ingestion` 采集）— 负责人：`待填`

| 任务单 | 阶段 | 分支名建议 | 精确改动路径与实施细则 | 完成判据（可执行验收） |
| --- | --- | --- | --- | --- |
| **T2-01** | S1 | `docs/core-catalog-ingest-audit` | 配置本机 JDK 21 + 测试库；核对 `catalog`、`governance`、`integrity`、`taxonomy`（14 个 Controller）及 `ingestion-service`（`AdminIngestionController`、适配器 `V6`–`V10`）与 69 AC 的对应情况，反馈缺口给成员 5。 | `./mvnw -B -pl services/core-service,services/ingestion-service test` 全绿。 |
| **T2-02** | S2 | `fix/governance-rebased-filter` | **解决治理工作台改判（rebase）承接候选沉底痛点**：<br>1. 在 `GovernanceController` 候选列表接口新增排序参数 `sort=createdAt|updatedAt` 与布尔筛选 `rebasedOnly=true|false`（保持 `created_at` 原始发现时间不被篡改）；<br>2. 在 `GovernanceMapper` 补齐对应 SQL 与索引（必要时新增 `core` 迁移 `V25__candidate_updated_sort_idx.sql`），与成员 5 的 `GovernanceView.vue` 对齐查询参数。 | 新增 `GovernanceControllerTest` 用例；`smoke-merge-preview.sh`、`smoke-merge-aftermath.py`、`smoke-merge-visibility.py` 全绿。 |
| **T2-03** | S2 | `feat/catalog-citation-integrity` | **引文导出、诚信撤稿通知与 302 零带宽外链核验**：<br>核对并加固 `PublicCitationController`、`PublicCitationExportController`（BibTeX / GB/T 7714 / RIS 服务端生成 `ADR-004`）、`AdminIntegrityController`（撤稿/更正/关注标记 `V13`）、外链全文下载 `302` 重定向白名单与来源暂停撤权（`ADR-001`、`V11`）。 | `PublicCitation*Test`、`AdminIntegrityControllerTest`、`IntegrityNoticeSchemaIT`、`SourceFieldWhitelistIT`、`smoke-citations.py`、`smoke-citation-batch.py`、`smoke-integrity.py` 全通过。 |
| **T2-04** | S2 | `feat/ingestion-batch-parquet` | **增量采集稳健性与标准化批量文件导入增强**：<br>1. 核查 `ingestion-service` 中 Crossref / OpenAlex / Wikidata / 文件导入适配器（`V5`–`V10`）的 `429 Retry-After` 退避、User-Agent 合规与任务停止/重试逻辑；<br>2. 增强文件导入适配器支持压缩 JSONL / CSV / Parquet 标准化分片流式入暂存表并带断点记录（必要时加 `ingestion` `V11__file_import_progress.sql`），避免单次大文件撑爆 `1G` 堆内存。 | `./mvnw -B -pl services/ingestion-service verify` 全绿；`smoke-ingestion.sh` 通过；单测覆盖分片断点续传与 `429` 退避。 |
| **T2-05** | S2 | `test/catalog-governance-it` | **多源冲突、同名消歧与纠错全链路回归**：<br>跑通并加固 `CoreSchemaInvariantsIT`、`SourceEvidenceConflictIT`、`SourceIntakeDisambiguationIT` 及 `smoke-corrections.py`、`smoke-dq-scan.py`、`smoke-redlines.py`（验证“来源原值永不被人工覆盖”红线）。 | 上述 3 个 IT 与 3 个 smoke 脚本 0 失败；`core` 与 `ingestion` 覆盖率均 $\ge 80\%$。 |
| **T2-06** | S3–S4 | `chore/prod-ingest-reconcile` | **上云真实采集与六项口径对账**：在高配机运行真实公开源小批量增量采集与交接，导出并核对 `AGENTS.md §3.1` 要求的 6 个数字（原始抓取数、暂存数、入库/拒绝数、去重成果实体数、公开有效数、读投影可检索数），严格区分 `REAL` 与压测 `SIMULATED`。 | 输出真实采集与口径对账记录至 `reports/`。 |

---

### 成员 3：后端 C（`query` 检索/统计/Neo4j 图投影、投影重建重试、Prometheus 指标、百万压测）— 负责人：`待填`

| 任务单 | 阶段 | 分支名建议 | 精确改动路径与实施细则 | 完成判据（可执行验收） |
| --- | --- | --- | --- | --- |
| **T3-01** | S1 | `docs/query-graph-baseline` | 本机拉起隔离测试基础设施（`ops/verify/test-infra-smoke.sh up` 或 `test-db.sh`），完整跑通 `query-service` 全部 160+ 单测与 5 个 IT（`ProjectionRecoveryIT`、`SearchSnapshotIT`、`Neo4jSchemaIT`、`GraphProjectionSyncIT`、`NetworkGraphQueryIT`）。 | 5 个 IT 全部 0 失败、0 跳过；输出本机运行耗时基线。 |
| **T3-02** | S2 | `fix/query-rebuild-retry` | **解决持续写入期全量投影重建放弃无重试痛点**：<br>改造 `query-service/.../projection/api/MaintenanceController` 及重建服务：当检测到导出期间 `core` 修订号跳变时，支持可配置的退避重试（如最多重试 $N=3$ 次或等待短暂静默窗口）并在响应/状态中明确记录重试次数与原因，确保不破坏快照一致性。 | 新增单测模拟并发修订跳变后第 2 次重试成功；并发写入下跑通 `smoke-projection-consistency.py`。 |
| **T3-03** | S2 | `feat/query-neo4j-ops` | **Neo4j 5.26 图投影运维闭环与双引擎对账**：<br>1. 完善 `MaintenanceController` 对 `GraphBackfillService`（全量回填）、`GraphProjectionReconciler`（PG↔Neo4j 差异对账修复）的管理端触发与只读进度查询（供成员 5 的 `OpsView.vue` 展示）；<br>2. 验证 `cn.query.graph` 在 PG-only / Shadow-Compare / Graph-Preferred 三种模式下的热切与 Neo4j 宕机秒级回退 PG。 | `NetworkGraphParityTest`、`NetworkQueryRouterTest`、`GraphProjectionSyncIT`、`NetworkGraphQueryIT` 全绿。 |
| **T3-04** | S2 | `feat/observability-metrics` | **三服务 Prometheus 指标统一暴露**：<br>在父 `pom.xml` / 三服务 `pom.xml` 与 `application.yml` 接入 `micrometer-registry-prometheus`（仅内网/受控暴露 `/actuator/prometheus`），暴露核心业务指标：Outbox 待发积压、Inbox 水位差、`GraphProjection` 滞后版本数、检索/网络查询分位耗时、毒事件计数。 | 本地启动服务请求 `/actuator/prometheus` 能抓取到 JVM、HikariCP 与上述自定义 `cn_*` 指标；与成员 5 Grafana 面板对齐指标名。 |
| **T3-05** | S2 | `feat/perf-suite-graph` | **百万/五百万容量造数与 PG vs Neo4j 对比压测脚本升级**：<br>扩展 `tests/perf/`（`seed-core.sql`、`seed-query.sql`、`load.mjs`）与 `ops/perf/stage-b.sh`：增加“一键将合成 `SIMULATED` 投影数据同步回填进 Neo4j”步骤，并在 `load.mjs` 中支持固定查询集分别压测 PG 模式与 Neo4j 模式的合作网络展开及 1–6 跳最短路径；本机先完成 **10 万条**预演。 | 本机 10 万条 `SIMULATED` 数据（`dataNature=ALL`）下跑通 `explain.sql` 与 `load.mjs`，标题无重复退化。 |
| **T3-06** | S3–S4 | `chore/perf-5m-benchmark` | **高配服务器全量压测与权威性能报告**：<br>倒数第 2 周在高配机依次执行 **100 万 → 500 万**容量灌库与 **$\ge 100$ 并发**混合压测，对比 PG vs Neo4j 在高度数合作网络下的 P50/P95/P99、RPS、错误率、CPU/内存占用，按 `AGENTS.md §3.1` 规范生成完整压测报告归档至 `reports/perf/`。 | 产出带时间戳、硬件规格、`counts.*.sql` 分层计数、`EXPLAIN ANALYZE` 与分位曲线的正式 Markdown 报告。 |

---

### 成员 4：前端 A（Perplexity 设计底座 + 10 个组件 + 13 个前台与门户核心页）— 负责人：`待填`

| 任务单 | 阶段 | 分支名建议 | 精确改动路径与实施细则 | 完成判据（可执行验收） |
| --- | --- | --- | --- | --- |
| **T4-01** | S1 | `feat/ui-perplexity-shell` | **落地 `DESIGN.md` 全局底座与导航骨架（S1 优先合入）**：<br>1. 重构 `frontend/src/styles.css`：写入 `--cn-*` 全套色彩/排版/圆角变量及 `.cn-panel`、`.cn-btn-primary/tonal/outline`、`.cn-table`、`.cn-badge--*` 通用类（兼容旧变量别名防止未改页面瞬间破版）；<br>2. 重构 `App.vue` 与 `router/`：实现 Perplexity 风格左侧安静窄栏（220–240px，分「发现 / 学者工作台 / 治理与运维」三组，窄屏折叠为抽屉）+ 右侧居中阅读画布。 | `npm run typecheck && npm run build && npm test` 全绿；桌面端（1440px）与窄屏（390px）布局无溢出。 |
| **T4-02** | S2 | `feat/ui-home-search` | **首页、检索结果流与基础检索组件改版**：<br>重构 `HomeView.vue`（20px 圆角 `1px` 细线大检索框 Composer + 快捷学科/热门入口）、`SearchView.vue`（顶部/侧边分面胶囊、衬线体文献标题、数据性质徽章、批量勾选引文导出栏）及组件 `SearchSuggest.vue`、`Pager.vue`、`NatureBadge.vue`。 | 检索联想、分面筛选、分页跳转、全选/取消勾选交互正常；`citationView.test.ts` 通过。 |
| **T4-03** | S2 | `feat/ui-achievement-citation` | **成果详情、引文导出与引文网络组件改版**：<br>重构 `AchievementDetailView.vue`（衬线大标题、作者认领角标、撤稿红/更正橙告警条、等宽字体引文预览与一键复制/下载、302 原文外链按钮、相关成果推荐）及组件 `CitationNetworkPanel.vue`、`CitationTrend.vue`。 | 补充前端单测（覆盖新增格式化/交互纯函数）；撤稿与缺字段告警展示符合 `DESIGN.md` 语义色。 |
| **T4-04** | S2 | `feat/ui-scholar-network-insight` | **学者主页、合作网络图谱与三大统计洞察页改版**：<br>重构 `ScholarDetailView.vue`、`NetworkView.vue`（近白画布 + `#016a71` 焦点学者高亮 + 悬停共同合格论文提示 + 最短合作路径逐跳论文证据时间轴）、`HotspotView.vue`、`TopicInsightView.vue`、`OrganizationView.vue` 及图表组件 `CoauthorGraph.vue`、`BarList.vue`、`YearTrend.vue`。 | 图谱缩放/点击选点、1–6 跳路径查询展示、空态/超时提示清晰；数字指标统一开启 `tabular-nums`。 |
| **T4-05** | S2 | `feat/ui-auth-personal-portal` | **登录注册与学者个人门户 5 页改版**：<br>重构 `LoginView.vue`、`RegisterView.vue`、`PortalView.vue`（认领搜索、上传证明附件、认领进度卡片）、`FavoritesView.vue`、`NotificationsView.vue`（站内信已读/归档 + 公告横幅）及组件 `ScholarProfileEditor.vue`、`AsyncBlock.vue`。 | 未登录访问受限门户正确引导登录；异步加载中/空态/错误重试态在 `AsyncBlock.vue` 全局统一。 |
| **T4-06** | S3–S4 | `fix/ui-public-polish` | **前台细节打磨与高配环境联调**：配合线上百万级真实/合成数据，检查超长论文标题、百人合著折叠、高密度子图渲染性能与窄屏响应式细节，修复成员 5 UI 自动化巡检扫出的前台样式缺陷。 | `npm run build` 零警告；线上首屏与交互无白屏、无控制台未捕获异常。 |

---

### 成员 5：前端 B（14 个设置/后台页 + UI 自动化回归）+ PM/QA 69 AC 总控 + 监控与 CD 上线 — 负责人：`待填`

| 任务单 | 阶段 | 分支名建议 | 精确改动路径与实施细则 | 完成判据（可执行验收） |
| --- | --- | --- | --- | --- |
| **T5-01** | S1 | `docs/ac-69-traceability` | **定稿原件校验与 69 AC 追踪总表建立**：<br>1. 取回 2026-11-11《软件系统分析与设计.zip》原件，核对 `docs/course/课程定稿索引.md` 中的 4 个 SHA-256；<br>2. 汇总成员 1–3 的模块核查结果，编写 `docs/course/AC-69-TRACEABILITY.md`（逐条登记 `AC编号 → 需求简述 → 对应 Controller/View → 验证脚本 → 当前状态`），将缺口在 GitHub 建 Issue 并设置 `main` 分支保护。 | SHA-256 核验记录真实可查；69 条 AC 100% 有明确归属人与验证脚本。 |
| **T5-02** | S2 | `feat/ui-settings-submissions` | **账号设置与投稿/成果认领管理 4 页改版**：<br>使用 `DESIGN.md` 第 6 节约定的 `--cn-*` 与 `.cn-panel`/`.cn-table` 重构 `AccountSettingsView.vue`（改密、注销申请状态）、`PortalSubmissionsView.vue`（多步投稿表单与草稿/审核态）、`PortalContributionsView.vue`、`NotFoundView.vue`。 | 表单校验、注销二次确认、投稿提交流程顺畅；`npm run typecheck && npm run build` 全绿。 |
| **T5-03** | S2 | `feat/ui-governance-review` | **治理与审核工作台 5 页改版（对接后端修复项）**：<br>重构 `GovernanceView.vue`（**新增“按最近更新 `updatedAt` 排序”与“仅看改判承接候选 `rebasedOnly`”开关**，对接 `T2-02`；保留合并预览对比面板）、`ReviewView.vue`（展示认领证明预览 + **对接 `T1-04` 的 OCR 预提取参考字段**）、`RelationReviewView.vue`、`SubmissionQueueView.vue`、`TodosView.vue`。 | 治理改判后承接候选一键筛出可见；认领审核支持填写通过/驳回理由并触发回执。 |
| **T5-04** | S2 | `feat/ui-ops-audit-admin` | **采集、引文、审计与系统运维 5 页改版**：<br>重构 `IngestionView.vue`（数据源启停、任务进度、退避倒计时、对接 `T2-04` 批量文件导入入口）、`CitationOpsView.vue`、`AuditView.vue`（`1px` 细线审计检索宽表，`1280px` 容器）、`OpsView.vue`（**对接 `T3-02`/`T3-03` 展示 Outbox/Inbox 水位、投影重建重试状态、Neo4j 图回填与对账面板**）、`AnnouncementView.vue`。 | 管理端全部页面对非管理员账号严格受服务端鉴权与路由守卫保护，无死链、无孤儿页。 |
| **T5-05** | S2 | `chore/ui-tests-and-grafana` | **UI 自动化回归脚本适配 + Prometheus/Grafana 监控栈编排**：<br>1. 同步更新 `tests/ui/` 下 9 个脚本（`audit-site.mjs`、`audit-controls.mjs`、`check-*.mjs`、`shoot-pages.mjs`）的选择器，使其在 Perplexity 新界面下全绿并生成最新全站截图；<br>2. 新增 `ops/monitoring/`（`compose.monitoring.yaml` + `prometheus.yml` + Grafana 仪表盘 JSON + Alertmanager 邮件告警规则，对接 `T3-04` 指标）。 | 本地整栈下 `audit-site.mjs` 与 `audit-controls.mjs` 0 失败；本地 Docker 起监控栈可看到三服务面板。 |
| **T5-06** | S3–S4 | `chore/final-cloud-release` | **最后两周高配机上云、容灾演练与课程终稿打包**：<br>1. 在高配机执行一次 `root` 初始化（`install-server.sh` + `install-web-sync.sh buaa`），配置 GitHub Secrets（`CN_SSH_HOST/USER/PORT/KEY`）与 `production` 环境审批，手动跑通 `cd-deploy`；<br>2. 执行 `ops/perf/restore-drill.sh` 完成真实数据库备份与独立库恢复对账；<br>3. 汇总 69 AC 终验结果、AI 使用声明、答辩演示脚本与最终提交归档包。 | `cd-deploy` 全绿且外网冒烟三项全 200；备份恢复行数 100% 对齐；仓库安全扫描 `ops/verify/security-scan.sh` 0 告警。 |

---

## 三、 四阶段分人验收清单（每个阶段结束时逐人交账）

### 阶段 1（S1）：基线对齐与骨架冻结（第 1 周前半｜纯本地）

| 成员 | 本阶段必须交付的具体产物 | 验收命令 / 判据 |
| --- | --- | --- |
| **成员 1** | 本机 JDK 21 环境就绪；`identity/portal/notification` 12 个 Controller 的 AC 核查小表 (`T1-01`) | `./mvnw -B -pl services/core-service test` → `BUILD SUCCESS` |
| **成员 2** | 本机 JDK 21 环境就绪；`catalog/governance/integrity/taxonomy` + `ingestion` 的 AC 核查小表 (`T2-01`) | `./mvnw -B -pl services/ingestion-service test` → `BUILD SUCCESS` |
| **成员 3** | 隔离测试库（`55432`/`16379`/`17687`）拉起并跑通 `query-service` 全部 5 个 `*IT` (`T3-01`) | `./mvnw -B -pl services/query-service -Pci -Dcn.it.skip=false verify` → 0 失败 |
| **成员 4** | 合入 `styles.css`（`--cn-*` tokens）+ `App.vue` Perplexity 左侧窄栏骨架 PR (`T4-01`) | `cd frontend && npm run typecheck && npm run build && npm test` → 全绿 |
| **成员 5** | 原件 ZIP SHA-256 核对结论 + `docs/course/AC-69-TRACEABILITY.md` 初稿 + GitHub Issues 建项 (`T5-01`) | GitHub Actions `ci.yml` 7 个 Job 在 `main` 分支全部绿灯 |

---

### 阶段 2（S2）：功能补齐、痛点修复与 27 页视觉改版（第 1 周后半 ～ 倒数第 3 周｜本地 + CI）

| 成员 | 本阶段必须交付的具体产物 | 验收命令 / 判据 |
| --- | --- | --- |
| **成员 1** | 异步 SMTP 邮件回执（含 `SMTP_ENABLED=false` 开关，`V24`）+ 权限边界加固 + OCR 预提取辅助 (`T1-02`～`T1-05`) | `core` 单测覆盖率 $\ge 80\%$；`ClaimConcurrencyIT` 及 `smoke-portal*`/`smoke-notifications.py` 全过 |
| **成员 2** | 治理改判 `updatedAt`/`rebasedOnly` 筛选修复 + 引文/诚信/302 核验 + 分片流式批量导入器 (`T2-02`～`T2-05`) | `core` & `ingestion` 覆盖率 $\ge 80\%$；3 个多源/消歧 IT 与 `smoke-merge-*`/`smoke-ingestion.sh` 全过 |
| **成员 3** | 投影重建并发重试修复 + Neo4j 对账运维接口 + 三服务 Prometheus 指标 + 10 万级双引擎压测预演 (`T3-02`～`T3-05`) | `smoke-projection-consistency.py` 并发下通过；`/actuator/prometheus` 可抓指标；10 万级 `load.mjs` 跑通 |
| **成员 4** | 10 个公共组件 + 8 个公共检索/图谱页 + 5 个个人门户页全部完成 Perplexity 风格升级 (`T4-02`～`T4-05`) | 13 个页面空态/错误态/窄屏完备；`npm run typecheck && npm run build && npm test` 全绿 |
| **成员 5** | 14 个设置与治理/运维后台页完成升级 + `tests/ui/*.mjs` 9 个脚本适配全绿 + `ops/monitoring/` 编排就绪 (`T5-02`～`T5-05`) | 本地整栈下 `node tests/ui/audit-site.mjs`、`audit-controls.mjs`、`bash tests/api/run-all.sh` 全通过 |

---

### 阶段 3（S3）：高配服务器上云部署与百万/五百万级压测（倒数第 2 周｜云端高配环境）

| 成员 | 本阶段必须交付的具体产物 | 验收命令 / 判据 |
| --- | --- | --- |
| **成员 1** | 线上真实 QQ SMTP 审核回执验证（验证后切回压测开关）(`T1-06` 前半) | 真实邮箱收到审核回执邮件；压测期确认零外部邮件阻塞 |
| **成员 2** | 线上真实公开源增量采集运行 + 治理积压清理 (`T2-06` 前半) | 采集任务零死循环，429 退避与交接进入 `core` 链路正常 |
| **成员 3** | **100 万 → 500 万**容量灌库 + **$\ge 100$ 并发** PG vs Neo4j 正式对比压测报告 (`T3-06`) | 报告归档至 `reports/perf/`，包含分层计数、`EXPLAIN ANALYZE`、P50/P95/P99、吞吐与 CPU/RAM 曲线 |
| **成员 4** | 大数据量下前台检索、百人合著、合作网络子图与引文导出线上体验调优 (`T4-06` 前半) | 线上真实百万库下检索页、详情页、网络页首屏与交互流畅无卡死 |
| **成员 5** | 高配机初始化（`install-server.sh` + `install-web-sync.sh`）+ `cd-deploy` 首次全绿上线 + Grafana 告警上线 (`T5-06` 前半) | `cd-deploy` 工作流绿灯；外网 `/`、`/core/actuator/health`、`/query/...` 全部返回 `200` |

---

### 阶段 4（S4）：容灾恢复演练、69 AC 终验与课程交付归档（最后 1 周｜收尾交付）

| 成员 | 本阶段必须交付的具体产物 | 验收命令 / 判据 |
| --- | --- | --- |
| **成员 1** | 学者门户“注册→认领→审核→回执→注销”答辩演示数据与脚本 (`T1-06` 后半) | 现场演示零报错，权限隔离反例（越权 403/404）可随时演示 |
| **成员 2** | `REAL / SIMULATED / MIXED` 六项数据质量口径终盘对账单 (`T2-06` 后半) | 六个统计口径前后闭合，不将合成压测数据混报为真实收录 |
| **成员 3** | Neo4j 故障降级演练（停 Neo4j 验证查询无缝回退 PG、恢复后水位追平）(`T3-06` 收尾) | 故障注入期间 `/public/network/*` 不出脏数据，恢复后对账 `0 diff` |
| **成员 4** | 全站最新高分辩率演示截图（配合 `shoot-pages.mjs`）与前端构建终检 (`T4-06` 后半) | 全站无旧风格残留、无断链、无控制台报错 |
| **成员 5** | 执行 `restore-drill.sh` 备份恢复演练归档 + `AC-69-TRACEABILITY.md` 终验闭环 + 安全扫描与提交包打包 (`T5-06` 后半) | `bash ops/verify/security-scan.sh` 0 告警；备份恢复表行数 100% 一致；课程提交包复查可正常解压打开 |
