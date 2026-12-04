# 5 人并行开发与协作设计规范（CognitaNexus Final 基线）

> 更新日期：2026-12-04｜适用仓库：`https://github.com/FloatingSoul423/final-code.git`（`main` 分支）
>
> 目标：让 **5 名成员从第 1 天起零等待并行开发**、工作量均衡、互不踩文件冲突；前期在本地与 GitHub Actions CI 完成验证，**最后两周**再统一上高配服务器压测与部署。

---

## 一、 5 人均衡并行分工与目录所有权（File Ownership）

原则：**拆散大模块、均摊工作量（每人约占总工作量 20%），确保第 1 天起 5 人同时开工且不互相阻塞。**

| 成员 | 角色定位 | 独占/主责目录与视图 | 现阶段任务（本地 + CI） | 最后两周任务（高配上线） |
| --- | --- | --- | --- | --- |
| **成员 1** | 后端 A：身份、门户与通知（`core` 前半） | `services/core-service/.../identity/`<br>`.../portal/`、`.../notification/`（约 12 个 Controller） | 补齐账号/注销、学者档案、认领审核、投稿与站内通知的 69 AC 边界及 `*IT`；接入异步 SMTP 邮件回执（`SMTP_ENABLED=false` 开关） | 联调线上认领/投稿/邮件链路；视余力接入轻量 RapidOCR 预填 |
| **成员 2** | 后端 B：目录、治理与采集（`core` 后半 + `ingestion`） | `services/core-service/.../catalog/`<br>`.../governance/`、`.../integrity/`、`.../taxonomy/`（约 14 个 Controller）<br>`services/ingestion-service/` | 补齐成果目录、引文导出、纠错治理、诚信审计的 69 AC 边界及 `*IT`；完善增量采集适配器与限流退避（`Retry-After`） | 在高配机执行真实增量采集与治理积压清理 |
| **成员 3** | 后端 C：检索、图网络、压测与监控（`query` + `perf`） | `services/query-service/`（7 个 Controller）<br>`ops/perf/`、`tests/perf/` | 打磨 Neo4j 5.26 图投影（`ADR-005`）与 Outbox/Inbox 水位一致；准备 Zstd Parquet 批量种子、k6 压测脚本与 Prometheus 指标暴露 | 在高配机跑百万级灌库、PG vs Neo4j P95 压测并输出报告 |
| **成员 4** | 前端 A：全站骨架 + 前台检索与门户（13 页） | `frontend/src/styles.css`、`App.vue`、`router/`<br>公共 8 页（`Home`、`Search`、`AchievementDetail`、`ScholarDetail`、`Network`、`Hotspot`、`TopicInsight`、`Organization`）+ 登录/门户 5 页（`Login`、`Register`、`Portal`、`Favorites`、`Notifications`） | 按 `DESIGN.md` 第 6 节落地 `--cn-*` tokens 与左侧窄导航骨架；完成 13 个高交互前台与门户核心页改版；跑通 `npm run build && npm test` | 配合线上真实数据微调检索与合作网络展示 |
| **成员 5** | 前端 B + 总控/上线（后台 14 页 + UI 测试 + PM/CD） | 门户设置与管理后台 14 页（`AccountSettings`、`PortalSubmissions`、`PortalContributions`、`Governance`、`Review`、`RelationReview`、`SubmissionQueue`、`Ingestion`、`CitationOps`、`Audit`、`Ops`、`Announcement`、`Todos`、`NotFound`）、`tests/ui/`、`.github/workflows/`、`ops/deploy/` | 复用 `.cn-table`/`.cn-badge` 模板并行改造 14 个列表/审核后台页并补齐 `tests/ui`；同时统筹 69 AC 缺口建 Issue、把关 PR 与 CI 7-Job、准备 Grafana 监控编排 | 主导高配服务器初始化（`install-server.sh` + `install-web-sync.sh`）、配置 Secrets 跑通 `cd-deploy` 与备份演练 |

---

## 二、 消除串行阻塞的 4 条并行设计规范

### 1. 前端双人零等待契约
- 成员 3 与成员 4 **不在同一天修改同一批 `.vue` 文件**。
- 成员 4 开发门户/后台页时，直接引用 `DESIGN.md` 第 6 节冻结的 `--cn-*` CSS 变量与 `.cn-panel` / `.cn-table` / `.cn-badge-*` 类名，无需等待成员 3 的导航骨架完全合并即可独立预览与提交。
- 公共组件（如 `AsyncBlock.vue`、`NatureBadge.vue`）如需新增 props，先发小 PR 过审合并，避免大改破坏对方页面。

### 2. 前后端并行与接口契约冻结
- 后端（成员 1、2）新增或修改接口时，**先在 Issue/PR 中贴出路径、请求/响应 JSON 与状态码（200/400/401/403/404）**。
- 前端先按约定 JSON 结构或现有接口联调，后端未就绪时在本地 Mock 响应，不因接口未合入而停工。
- 涉及三服务共享类型（`libraries/shared-kernel/`）或 Outbox 事件结构变更时，**必须遵循“只增字段、不删不改旧字段”**的向后兼容原则，且需成员 1 + 成员 2 交叉评审。

### 3. 数据库 Flyway 迁移防冲突规范
- `core_db`、`ingestion_db`、`query_db` 各自独立，分别由对应服务负责人维护。
- **严禁修改已合并到 `main` 的历史 `V*.sql` 文件**。
- 新增迁移脚本统一采用递增版本号，**拉取最新 `main` 后再确定自己的 `V<N>__<topic>.sql` 编号**，并在 PR 标题注明迁移编号，防止两人撞号。

### 4. Git 分支与每日集成节奏
- 所有任务从最新 `main` 拉取短生命周期分支：`feat/<issue>-<topic>`、`fix/<issue>-<topic>`、`chore/<topic>`。
- **小步快跑**：单个 PR 尽量控制在单一职责内，确保 GitHub Actions CI（`Backend Quality`、`Frontend Quality`、`Database Integration`、`Graph Integration`、`Cross-Service Integration`、`API Contract`、`Security`）全部绿灯。
- **交叉评审**：至少 1 名非作者成员 Review 通过后合并到 `main`；每天开发前先 `git pull --rebase origin main` 保持同步。
- **安全红线**：`.env`、数据库真实密码、SMTP 授权码、SSH 私钥、个人认领证明材料严禁提交至 Git。
