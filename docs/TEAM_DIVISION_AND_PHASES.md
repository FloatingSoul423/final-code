# CognitaNexus 5 人均衡分工与分阶段验收手册（视觉重塑 + 性能与验收闭环版）

> 更新日期：2026-12-06｜基准版本：`main` @ `f504d44`  
> 核心调整：鉴于 PR #1 已完成大部分新后端底座，而**前端全站视觉重塑（28 页 + 设计系统去土味）与自动化测试/高并发收口**成为当前最大工作量，按 **“3 人主攻前端/全栈界面 + 2 人主攻后端高并发/CI/规则测试/压测交付”** 重新均摊，确保 **每人精确承担 ~20% 工作量** 且互不踩文件冲突。

---

## 一、 5 人工作量均摊总览与文件独占边界（零冲突）

| 成员 | 角色定位 | 独占代码与文档边界 | 工作量占比与平衡依据 |
| --- | --- | --- | --- |
| **成员 1** | **前端主程 A：设计系统底座 + 公共发现与检索门面（8 页）** | `styles.css`、`App.vue`、新增 `CnIcon.vue` & `SearchComposer.vue`<br>视图 8 个：`HomeView`、`SearchView`、`IndexedExploreView`、`AchievementDetailView`、`ScholarDetailView`、`NetworkView`、`HotspotView`、`TopicInsightView`、`OrganizationView`（其中 `Search` 与 `Indexed` 融合收口） | **~20%**：承担全站去土味底座与最高视觉要求的门面检索/图谱页 |
| **成员 2** | **前端主程 B：认证与学者工作台（9 页）+ 浏览器 UI 巡检脚本（9 个）** | 视图 9 个：`LoginView`、`RegisterView`、`PortalView`、`PortalContributionsView`、`PortalSubmissionsView`、`FavoritesView`、`NotificationsView`、`AccountSettingsView`、`NotFoundView`<br>组件精修：`ScholarProfileEditor`、`AsyncBlock`、`Pager`<br>测试：`tests/ui/*.mjs`（全部 9 个脚本） | **~20%**：9 个用户交互表单页 + 9 个自动化 UI 巡检脚本适配 |
| **成员 3** | **全栈开发 C：治理与运维后台（10 页）+ 治理排序后端小接口** | 视图 10 个：`OpsView`、`IngestionView`、`GovernanceView`、`ReviewView`、`RelationReviewView`、`SubmissionQueueView`、`CitationOpsView`、`AuditView`、`AnnouncementView`、`TodosView`<br>后端单点：`GovernanceController` / `GovernanceMapper`（`updatedAt`/`rebasedOnly`） | **~20%**：统一 `.cn-data-table` 改造 10 个后台台账页（含 Kùzu 运维面板）+ 自闭环修掉治理沉底痛点 |
| **成员 4** | **后端与性能主程：修绿 CI + 500 并发屏障优化 + 检索契约收口与压测** | `.github/workflows/ci.yml`（`kuzu-and-ops-smoke`）<br>`services/query-service/`（`PublicBarrierGuard`、`MaintenanceController`、`kuzu/`）<br>`core` `/internal/v1/public-barrier`<br>`tests/perf/`、`tests/api/smoke-kuzu-search.py` | **~20%**：攻克 CI 红灯、500 并发 Singleflight 屏障与连接池、PG/Kùzu 对账及最后两周 500 万压测 |
| **成员 5** | **后端 QA 与交付主程：SPEC `T01–T36` 自动化 + `FR16`/UML 核验 + 上云与 69 AC 终验** | `services/core-service/` & `ingestion-service/` 新增规则测试类<br>`tests/api/smoke-email-smtp.py` & `smoke-ai-assist.py`<br>`docs/course/`（69 AC 追踪表、3 张 UML 图源、合规检查）<br>`ops/deploy/`、`ops/backup/`、`ops/observability/` | **~20%**：36 个固定样例自动化 + 四类成果核验 + 新增 API 烟测 + 上云发布/异地恢复与 69 AC 闭环 |

---

## 二、 25 张精细化任务单（每人固定 5 张，`M1` ～ `M5`）

### 成员 1：前端主程 A（去土味底座 + 公共发现与检索门面）— 负责人：`待填`
| 单号 | 阶段 | 分支建议 | 具体改造内容与文件 | 完成验收标准（DoD） |
| --- | --- | --- | --- | --- |
| **M1-01** | S1 | `feat/ui-design-foundation` | **根治“丑”的全局底座（第 1 优先级合入）**：<br>1. 清理 `styles.css`：删掉 `SimSun` 兜底，清理旧 `.panel-head` 灰条与 `.metric` 粗顶线，建立纯白细边微阴影卡片与 `.cn-data-table` 现代无竖线表格样式；<br>2. 新增 `components/CnIcon.vue`（统一 `1.5px` 线性 SVG 图标库）与 `components/SearchComposer.vue`（Perplexity 双层大检索框：上层输入 + 下层模式/年份胶囊 + 圆形箭头按钮）；<br>3. 净化 `App.vue`：替换全部 `◎❖⌕` 杂符为 `<CnIcon>`；在首页自动隐藏顶栏搜索框；把全宽警告条收纳为顶栏右侧轻量口径/水位状态胶囊；折叠后台运维分组。 | `npm run typecheck && npm run build` 全绿；桌面端与窄屏无破版，成员 2、3 可直接复用 `<CnIcon>` 与 `.cn-data-table`。 |
| **M1-02** | S2 | `feat/ui-home-and-search` | **重做 `HomeView.vue` 并打通 `SearchView.vue` / `IndexedExploreView.vue`**：<br>1. `HomeView`：大留白首屏 + 居中双层 `SearchComposer` + 热门学科探索胶囊 + 清爽无顶线四维规模卡与分布图（删掉生硬免责声明长段）；<br>2. 统一检索体验：将左侧重复的「500万索引库」并入 `SearchView` 顶部的「标准筛选检索 / 极速全文与语义探索（Kùzu）」顺滑切换（保留 `/indexed` 路由兼容跳转），保留防抖、`AbortController` 与 `CitationCopyModal` 批量引文导出。 | 首页首屏干净高级、无双搜索框；检索切换、分面、游标/页码分页与引文单测 `citationView.test.ts` 全绿。 |
| **M1-03** | S2 | `feat/ui-detail-and-scholar` | **精修 `AchievementDetailView.vue` 与重做 `ScholarDetailView.vue`**：<br>优化文献详情页衬线大标题、元数据呼吸间距、撤稿/更正柔和提示卡、302 原文按钮与相似论文推荐区；重做学者档案页头部名片、机构历史、高被引代表作与认领引导按钮。 | 50+ 作者折叠（`AuthorList`）、超长标题、无 DOI/无摘要空态排版优雅。 |
| **M1-04** | S2 | `feat/ui-network-and-insights` | **重做 `NetworkView.vue`、`HotspotView.vue`、`TopicInsightView.vue`、`OrganizationView.vue`**：<br>将合作网络图谱放入干净的浅白圆角画布（清晰区分 `FR12` 四类共同成果合作网与 `IN01` 共同论文最短路径逐跳证据链）；统一热点、领域洞察（含 AI 趋势总结卡片样式）与机构排行页的图表色板与 `tabular-nums` 对齐。 | 图谱交互流畅，逐跳证据可点击跳转论文详情，无内联杂乱 `style`。 |
| **M1-05** | S3–S4 | `fix/ui-showcase-polish` | **线上大数据量视觉走查与答辩级截图定稿**：配合 500 万库微调首屏加载骨架屏/过渡态，输出全套高颜值答辩展示截图。 | 零控制台报错，`npm run build` 零警告。 |

---

### 成员 2：前端主程 B（认证与学者门户 9 页 + 浏览器 UI 巡检脚本）— 负责人：`待填`
| 单号 | 阶段 | 分支建议 | 具体改造内容与文件 | 完成验收标准（DoD） |
| --- | --- | --- | --- | --- |
| **M2-01** | S1 | `feat/ui-auth-cards` | **重做 `LoginView.vue`、`RegisterView.vue`、`NotFoundView.vue`**：<br>采用居中留白极简认证卡片（`400px` 宽、细边框、清晰错误反馈、密码可见切换与回车提交）及优雅的 404 引导页。 | 登录、注册、必改初始口令跳转链路顺畅，窄屏居中自然。 |
| **M2-02** | S2 | `feat/ui-scholar-portal-core` | **重做 `PortalView.vue`、`PortalContributionsView.vue`、`ScholarProfileEditor.vue`**：<br>将学者认领搜索、S3 证明材料上传（文件类型/大小校验与进度提示）、认领审核状态时间轴、本人成果确认/排除操作改造为清爽的分步工作台界面。 | 认领申请、证明上传、成果关系确认交互清晰，无拥挤表单。 |
| **M2-03** | S2 | `feat/ui-submissions-account` | **重做 `PortalSubmissionsView.vue` 与精修 `AccountSettingsView.vue`**：<br>优化四类成果（论文/专利/项目/获奖）动态字段补录表单分组排版；完善账号设置页中的邮箱验证码绑定（对接异步 SMTP 回执前置条件）、改密与账号注销二次确认弹窗。 | 邮箱验证码绑定、改密、投稿草稿与提交流程完整可用。 |
| **M2-04** | S2 | `feat/ui-favorites-notif-blocks` | **重做 `FavoritesView.vue`、`NotificationsView.vue` 及通用组件 `AsyncBlock.vue`、`Pager.vue`**：<br>统一收藏列表、站内通知（未读圆点、一键已读、归档切换）、全局异步加载骨架/空态/错误重试块（`<CnIcon>` 线性插图）与极简分页器。 | 全站空态、加载态、错误态视觉彻底告别简陋纯文字框。 |
| **M2-05** | S2–S4 | `test/ui-playwright-sync` | **适配并跑绿 `tests/ui/*.mjs` 全部 9 个浏览器巡检脚本**：<br>对照新侧栏、新 `SearchComposer` 与改版页面更新 `audit-site.mjs`、`audit-controls.mjs`、`check-*.mjs`、`shoot-pages.mjs` 中的 DOM 选择器，确保本地整栈与上线后 UI 自动化回归 100% 通过。 | `audit-site.mjs`（0 死链/白屏）与 `audit-controls.mjs`（0 失效控件）全绿。 |

---

### 成员 3：全栈开发 C（治理与运维后台 10 页 + 治理排序后端接口）— 负责人：`待填`
| 单号 | 阶段 | 分支建议 | 具体改造内容与文件 | 完成验收标准（DoD） |
| --- | --- | --- | --- | --- |
| **M3-01** | S1 | `fix/governance-rebased-sort` | **自闭环解决治理台改判（rebase）承接候选沉底问题（后端 + 前端）**：<br>1. 在 `GovernanceController` / `GovernanceMapper` 增加 `sort=createdAt|updatedAt` 与 `rebasedOnly=true|false` 筛选（必要时补 `core V25` 索引）；<br>2. 精修 `GovernanceView.vue`：接入上述筛选胶囊，优化合并预览双栏对比卡与 AI 消歧建议（`advisoryOnly`）徽章排版。 | `GovernanceControllerTest` 与 `smoke-merge-*` 全绿；改判承接候选一键置顶可见。 |
| **M3-02** | S2 | `feat/ui-ops-and-ingestion` | **重做核心运维台 `OpsView.vue` 与 `IngestionView.vue`**：<br>1. `OpsView`：展示 Outbox/Inbox 水位、PG 重建状态，并**新增 Kùzu 快照版本/增量回放水位/Redis Bloom/向量索引健康卡片**；<br>2. `IngestionView`：用 `.cn-data-table` 与状态胶囊清晰展示各数据源配额、`429` 退避倒计时、任务启停重试及 Parquet 批次交接指引。 | 运维指标一目了然，非管理员访问受权限守卫拦截。 |
| **M3-03** | S2 | `feat/ui-review-workbenches` | **精修 `ReviewView.vue` 并重做 `RelationReviewView.vue`、`SubmissionQueueView.vue`、`TodosView.vue`**：<br>打造清爽的左右分栏审核台（左侧申请人/成果详情与 S3 证明安全预览，右侧 RapidOCR/Ollama 辅助参考字段 + 通过/驳回操作区），统一待办汇总卡片。 | 审核流转、驳回理由必填校验、OCR 建议带“仅供参考”标识清晰美观。 |
| **M3-04** | S2 | `feat/ui-audit-citation-ann` | **重做 `AuditView.vue`、`CitationOpsView.vue`、`AnnouncementView.vue`**：<br>用无竖线宽表（`1280px`）+ 顶部紧凑筛选条重构操作审计日志、引用网络与诚信撤稿运维台、系统公告发布管理页。 | 全部 10 个管理页告别灰头方框，视觉与前台完全统一。 |
| **M3-05** | S3–S4 | `chore/admin-ux-walkthrough` | **管理后台全流程走查与答辩后台演示准备**：配合线上环境验证“异常治理合并、认领审核、诚信撤稿标记、水位监控”四条后台演示动线零瑕疵。 | 后台 10 页无断链、无样式错位、窄屏表格支持平滑横向滚动。 |

---

### 成员 4：后端与性能主程（修绿 CI + 500 并发屏障优化 + 检索契约收口与压测）— 负责人：`待填`
| 单号 | 阶段 | 分支建议 | 具体改造内容与文件 | 完成验收标准（DoD） |
| --- | --- | --- | --- | --- |
| **M4-01** | S1 | `fix/ci-kuzu-smoke-green` | **【P0 紧急】修绿 GitHub Actions `Kuzu & Ops Smoke`（Exit Code 100）**：<br>改造 `.github/workflows/ci.yml` 第 7 个 Job，用标准 `services: postgres:16-alpine` 容器替代失败的 `apt-get install postgresql-16`（或修正安装源）并调整 `kuzu-isolated-smoke.py` 连接方式；顺带消除 Node 20 / `setup-java@v4` 弃用警告。 | PR 与 `main` 上 GitHub Actions **8/8 Job 全部绿灯**，`kuzu-isolated-smoke.py` 真实跑通。 |
| **M4-02** | S2 | `feat/barrier-singleflight-500vu` | **攻克 500 并发公开水位屏障瓶颈 + PG 重建重试**：<br>1. `core` `/internal/v1/public-barrier` 改读进程内原子快照（仅写事务推进时刷新，**0 SQL**）；<br>2. `query` `PublicBarrierGuard` 引入 **In-flight Singleflight 飞途请求合并** + Keep-Alive 连接池（严格保持零过期缓存与撤权线性化，消除 500 倍内部 HTTP 放大）；<br>3. `MaintenanceController` 增加持续写入下 PG 重建遇 revision 跳变的退避重试；将 `core`/`query` Hikari、Tomcat、Lettuce 池上限全面环境变量化。 | 新增并发 Singleflight 与撤权即时拒绝单测；并发写入下 `smoke-projection-consistency.py` 通过。 |
| **M4-03** | S2 | `test/kuzu-pg-contract-align` | **Kùzu 与 PG 公开检索/合作网络契约对照与烟测补齐**：<br>对照 SRS/SPEC V2.1 核验 `/search/achievements` 与 `/search/indexed-*`、`KUZU_SHADOW_COMPARE` 合作网络的一致性，编写 `tests/api/smoke-kuzu-search.py`（覆盖水位滞后 503、游标篡改 409、Bloom 防穿透、302 跳转、关闭 Kùzu 回退 PG）。 | `smoke-kuzu-search.py` 与 `NetworkGraphParityTest` 全绿。 |
| **M4-04** | S2 | `feat/perf-local-rehearsal` | **本地 1 万～10 万级双栈压测预演**：<br>调优 `tests/perf/load.mjs`（`undici` 连接池）与 `tests/perf/load-kuzu.js`（k6），在本地跑通“Parquet 导出 → Kùzu 快照发布 → Bloom 注入 → 500 VU 压测脚本”全套命令链。 | 压测脚本零自身连接池阻塞，指标正常上报 Prometheus。 |
| **M4-05** | S3–S4 | `chore/cloud-5m-benchmark` | **最后两周云端高配机 500 万规模 / 100～500+ 并发压测与权威报告**：<br>协同同可用区独立 `k6` 发压机，挂载按 [ADR-008](architecture/ADR-008-ladybugdb-read-projection.md) 预构建的 `projection.lbug` 快照完成小样本、10 万真实增量、**≥500 万去重成果 / 100～500+ 并发**正式压测及回退演练，按 `AGENTS.md §3.1` 归档报告至 `reports/perf/`。 | 错误率 $<0.1\%$，P50/P95/P99 满足 SRS NF02 阈值，Grafana 截图与分层计数完整。 |

---

### 成员 5：后端 QA 与交付主程（SPEC `T01–T36` 自动化 + `FR16`/UML 核验 + 上云与 69 AC 终验）— 负责人：`待填`
| 单号 | 阶段 | 分支建议 | 具体改造内容与文件 | 完成验收标准（DoD） |
| --- | --- | --- | --- | --- |
| **M5-01** | S1 | `chore/repo-privacy-and-uml` | **【P0】仓库隐私合规收口、分支对齐与 3 张 UML 图源修正**：<br>1. 协同管理员将 `final-code` 设为 Private（或筛查脱敏 `docs/course/` 实名过程文件），将 `dev` 同步至 `main`；<br>2. 按 `03-现行需求追踪与双组评审闭环.md` §78 修正 3 处 UML 图源差异（`FR12` 四类共同成果 vs `IN01` 论文子图、认领活动图三泳道、认领申请状态与 `Authorship` 状态分离）并重新渲染导出。 | 隐私风险清零；图源 `.puml/.dot` 与导出图一致且无手改痕迹。 |
| **M5-02** | S2 | `test/spec-t01-t36-suite` | **SPEC 书面固定样例 `T01–T36` 全量 JUnit 自动化**：<br>对照 `02-SPEC-03组-可御风雪可燃冰.docx` 将 `T01–T36`（含 `T24 → FR15-03`、`T36 → FR15-06`、清洗/去重/消歧/认领守卫固定样例）编写为可重复执行的 JUnit 5 参数化测试集，解决追踪表“目前没有机器运行记录”缺口。 | `./mvnw -B verify` 自动执行全部 36 个 SPEC 固定样例且 100% 通过，三服务覆盖率均 $\ge 80\%$。 |
| **M5-03** | S2 | `feat/fr16-four-types-verify` | **四类成果（论文/专利/项目/获奖 `FR16`）合规样本与 API 烟测补齐**：<br>1. 核查专利/科研项目/获奖在采集、去重、统计与 `FR12` 建边中的完整性，严格落实数据源再展示许可核查（无授权来源严禁抓取再分发，演示数据显式标 `SIMULATED`）；<br>2. 编写 `tests/api/smoke-email-smtp.py` 与 `smoke-ai-assist.py`（验证邮箱绑定、SMTP Mock、S3 证明鉴权与到期清理、`advisoryOnly=true`）。 | 本地整栈跑通 `bash tests/api/run-all.sh`，新增脚本全部通过。 |
| **M5-04** | S2 | `chore/observability-verify` | **可观测性与告警链路本地演练**：<br>使用 `ops/compose/compose.observability.yaml` 验证 Prometheus 抓取、`kuzu-dashboard.json` 面板渲染及 `kuzu-alerts.yml`（`401/403` 越权突增、5xx、P95 超标、水位滞后）触发 Alertmanager 告警路由。 | 模拟异常请求可在 Alertmanager 观察到告警触发。 |
| **M5-05** | S3–S4 | `chore/cloud-deploy-and-69ac` | **最后两周上云发布、S3 异地恢复演练与 69 AC 终验归档**：<br>1. 初始化云主机（`compose.huawei-32g.yaml` / `install-server.sh` + `install-web-sync.sh`），配置 GitHub Secrets 跑通手动审批 `cd-deploy`；<br>2. 执行 `ops/backup/s3-backup.py` + `ops/perf/restore-drill.sh` 完成对齐 Outbox 水位的异地恢复对账；<br>3. 将 `03-现行需求追踪与双组评审闭环.md` 中 **69 条 AC 从 `NOT RUN` 全部更新为实测证据**，组织双组成员真实签认打包。 | `cd-deploy` 外网冒烟全 `200`；备份恢复行数 100% 对齐；`security-scan.sh` 0 告警；69 条 AC 100% 闭环。 |

---

## 三、 四阶段推进与逐人交账时间表

| 阶段 | 时间窗口 | 本阶段全员硬性验收门禁（全部达标进入下一阶段） |
| --- | --- | --- |
| **S1：止血与美底座** | 第 1～3 天（纯本地 + CI） | 1. 成员 4 修绿 CI `Kuzu & Ops Smoke`，达成 **GitHub Actions 8/8 全绿**（`M4-01`）；<br>2. 成员 1 合入去 `SimSun` 新 `styles.css` + `<CnIcon>` + 双层 `<SearchComposer>` + 净化版 `App.vue`（`M1-01`）；<br>3. 成员 2 完成登录/注册/404 极简改版（`M2-01`）；成员 3 完成治理 `updatedAt`/`rebasedOnly` 前后端闭环（`M3-01`）；成员 5 完成仓库隐私收口与 3 张 UML 修正（`M5-01`）。 |
| **S2：全站焕新与高并发/规则闭环** | 主力开发期（至倒数第 3 周末，纯本地 + CI） | 1. **前端 28 个页面 100% 完成真·Perplexity 视觉升级**，无杂符图标、无老式灰头表头、无双搜索框（`M1-02~04`、`M2-02~04`、`M3-02~04`）；<br>2. **高并发屏障 Singleflight + 0-SQL 快照**落地，本地 1 万～10 万级压测预演通过（`M4-02~04`）；<br>3. **SPEC `T01–T36` 全部自动化通过**，`tests/ui` 9 脚本与 `tests/api/run-all.sh` 全绿，三服务覆盖率 $\ge 80\%$（`M2-05`、`M5-02~04`）。 |
| **S3：高配云端上线与 500 万压测** | 倒数第 2 周（启用高配云主机 + 独立发压机） | 1. 成员 5 跑通 `cd-deploy` 上线与 Grafana/Alertmanager 告警监控（`M5-05` 前半）；<br>2. 成员 4 协同独立 `k6` 发压机完成 **≥500 万去重成果、100～500+ 并发**正式压测与 Kùzu→PG 故障回退演练，输出完整性能报告（`M4-05`）；<br>3. 成员 1、2、3 完成线上 500 万真实/合成数据下的前后台视觉与交互终调（`M1-05`、`M2-05`、`M3-05`）。 |
| **S4：异地容灾演练与 69 AC 交付** | 最后 1 周（收尾答辩） | 1. 完成 `s3-backup.py` + `restore-drill.sh` 异地备份恢复与行数对账；<br>2. `03-现行需求追踪与双组评审闭环.md` **69 条 AC 全部填入真实运行证据**；<br>3. `ops/verify/security-scan.sh` 0 告警，双组成员完成真实签认并导出最终课程交付压缩包。 |
