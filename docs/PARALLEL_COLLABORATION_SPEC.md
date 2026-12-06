# 5 人并行开发与协作设计规范（CognitaNexus Final 基线）

> 更新日期：2026-12-06｜适用仓库：`https://github.com/FloatingSoul423/final-code.git`（`main` @ `f504d44`）
>
> 目标：在 PR #1 合入 Kùzu/S3/SMTP/AI 底座后，让 **5 名成员围绕“前端全站视觉重塑 + 高并发加固 + 规则测试与上云终验”零等待并行开发**、每人工作量精确均摊 ~20%、互不踩文件冲突。详细任务单见 [TEAM_DIVISION_AND_PHASES.md](TEAM_DIVISION_AND_PHASES.md)。

---

## 一、 5 人均衡并行分工与目录所有权（File Ownership）

原则：**按剩余真实工作量重新配比（3 人主攻前端/全栈界面去土味 + 2 人主攻高并发/CI/规则自动化与上云验收），每人 ~20% 工作量，严禁未经协调修改他人独占文件。**

| 成员 | 角色定位 | 独占/主责目录与视图 | 现阶段任务（本地 + CI） | 最后两周任务（高配上线） |
| --- | --- | --- | --- | --- |
| **成员 1** | 前端主程 A：设计底座 + 公共发现门面 | `styles.css`、`App.vue`、`CnIcon.vue`、`SearchComposer.vue`<br>公共页：`Home`、`Search`+`IndexedExplore`（融合）、`AchievementDetail`、`ScholarDetail`、`Network`、`Hotspot`、`TopicInsight`、`Organization` | 清除 `SimSun` 与老式灰头表头，落地线性 SVG 图标与双层大 Composer；完成首页与核心公共页真·Perplexity 重构 | 线上 500 万库前台视觉精调与答辩截图定稿 |
| **成员 2** | 前端主程 B：认证与学者门户 + UI 巡检 | 认证与门户 9 页：`Login`、`Register`、`Portal`、`PortalContributions`、`PortalSubmissions`、`Favorites`、`Notifications`、`AccountSettings`、`NotFound` + `tests/ui/*.mjs` | 重做登录注册卡片与学者认领/投稿/通知工作台；统一 `AsyncBlock` 空态/骨架；修复全部 9 个 `tests/ui/*.mjs` 巡检脚本 | 线上环境全站浏览器自动化回归走查 |
| **成员 3** | 全栈开发 C：管理与运维后台 + 治理筛选 | 管理后台 10 页：`Ops`、`Ingestion`、`Governance`、`Review`、`RelationReview`、`SubmissionQueue`、`CitationOps`、`Audit`、`Announcement`、`Todos` + `GovernanceController` | 统一无竖线宽表 `.cn-data-table` 改造 10 个后台页（`OpsView` 接入 Kùzu 状态面板）；前后端自闭环补齐治理 `updatedAt`/`rebasedOnly` 筛选 | 线上管理后台四条核心演示动线走查 |
| **成员 4** | 后端与性能主程：CI 止血 + 500 并发 + 压测 | `.github/workflows/ci.yml`（第 7 Job）、`query-service`（`PublicBarrierGuard`、`MaintenanceController`、`kuzu/`）、`core` 屏障接口、`tests/perf/`、`smoke-kuzu-search.py` | 修绿 CI `Kuzu & Ops Smoke`（达 8/8 绿灯）；落地屏障 Singleflight 合并与 0-SQL 快照；收口 Kùzu/PG 检索对照与本地压测预演 | 协同同可用区独立 `k6` 发压机完成 ≥500 万规模 / 100～500+ 并发压测报告 |
| **成员 5** | 后端 QA 与交付主程：`T01–T36` + 上云终验 | `core`/`ingestion` 规则单测、`smoke-email-smtp.py` & `smoke-ai-assist.py`、`docs/course/`（UML & 69 AC）、`ops/deploy/` & `ops/backup/` | 仓库隐私合规收口与 3 张 UML 修正；将 SPEC `T01–T36` 全量转为 JUnit 自动化；核查四类成果 `FR16` 并跑通 `run-all.sh` | 主导云端 `cd-deploy` 上线、S3 异地恢复演练与 69 条 AC 逐条翻绿签认 |

---

## 二、 消除串行阻塞的 4 条并行设计规范

### 1. 前端三人零等待契约
- **文件完全隔离**：成员 1（公共页）、成员 2（认证与学者门户页）、成员 3（治理与运维后台页）各自拥有完全不重叠的 `.vue` 视图文件。
- 成员 1 在第 1～2 天优先合入 `styles.css`、`CnIcon.vue` 与 `SearchComposer.vue`；在此之前，成员 2、3 直接使用 `DESIGN.md` 第 6、7 节冻结的 `--cn-*` 变量与语义规范独立开发页面。
- 公共组件（如 `AsyncBlock.vue`、`AuthorList.vue`）如需扩展 Props，保持默认值向后兼容并提小 PR 快速合入。

### 2. 前后端并行与接口契约冻结
- 后端绝大部分新接口已在 `f504d44` 合入；如成员 3、4 微调查询参数（如 `GovernanceController` 的 `rebasedOnly`），先贴出请求/响应 JSON 样例并保持旧参数默认行为不变。
- 涉及 `libraries/shared-kernel/` 或 Outbox 事件结构变更时，严格遵循“只增字段、不删不改旧字段”原则。

### 3. 数据库 Flyway 迁移防冲突规范（注意 `f504d44` 最新版本号！）
- 当前最新迁移号：**`core_db` 已到 `V24`、`ingestion_db` 已到 `V10`、`query_db` 已到 `V9`**。
- **严禁修改已合并到 `main` 的历史 `V*.sql` 文件**；后续如有新增迁移，必须从 **`core V25`、`ingestion V11`、`query V10`** 起编，并在提 PR 前先 `rebase main` 核对序号。

### 4. Git 分支与每日集成节奏
- 所有任务从最新 `main` 拉取短生命周期分支：`feat/<topic>`、`fix/<topic>`、`test/<topic>`、`chore/<topic>`。
- **小步快跑**：确保 GitHub Actions CI **全部 8 个 Job**（含修复后的 `Kuzu & Ops Smoke`）全绿，至少 1 名非作者成员 Review 通过后合入 `main`。
- **安全红线**：`.env`、数据库真实密码、SMTP 授权码、SSH 私钥、个人认领证明材料严禁提交至 Git。
