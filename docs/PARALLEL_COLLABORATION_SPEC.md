# 5 人并行开发与协作设计规范（CognitaNexus Final 基线）

> 更新日期：2026-12-04｜适用仓库：`https://github.com/FloatingSoul423/final-code.git`（`main` 分支）
>
> 目标：让 **5 名成员从第 1 天起零等待并行开发**、工作量均衡、互不踩文件冲突；前期在本地与 GitHub Actions CI 完成验证，**最后两周**再统一上高配服务器压测与部署。

---

## 一、 5 人均衡并行分工与目录所有权（File Ownership）

原则：**每人拥有清晰的代码目录与分支，严禁未经协调直接修改他人专属目录下的业务代码。**

| 成员 | 角色定位 | 独占/主责目录与视图 | 现阶段任务（本地 + CI） | 最后两周任务（高配上线） |
| --- | --- | --- | --- | --- |
| **成员 1** | 核心后端（`core-service`） | `services/core-service/` | 对照 69 AC 补齐认领、投稿、引文、权限边界（401/403/404）；接入异步 SMTP 回执（`SMTP_ENABLED=false` 开关）；补齐单测（$\ge 80\%$）与 `*IT` | 联调线上核心链路；视余力接入轻量 RapidOCR 预填 |
| **成员 2** | 采集与查询后端（`ingestion` + `query`） | `services/ingestion-service/`<br>`services/query-service/`<br>`ops/perf/` | 完善增量采集与限流退避（`Retry-After`）；打磨 Neo4j 5.26 图投影与 Outbox/Inbox 水位一致；准备 Zstd Parquet 批量种子与 k6 压测脚本 | 在高配机执行百万级灌库与 PG vs Neo4j P95 压测报告 |
| **成员 3** | 前端 A（骨架 + 公共检索端） | `frontend/src/styles.css`<br>`frontend/src/App.vue`<br>`frontend/src/router/`<br>公共页 8 个：`HomeView`、`SearchView`、`AchievementDetailView`、`ScholarDetailView`、`NetworkView`、`HotspotView`、`TopicInsightView`、`OrganizationView` | 按 `DESIGN.md` 第 6 节契约落地 `--cn-*` tokens 与左侧窄导航骨架；完成 8 个核心公共检索、详情与图谱页改版；跑通 `npm run build && npm test` | 配合线上真实数据微调检索与合作网络展示 |
| **成员 4** | 前端 B（门户 + 后台 + UI 测试） | 门户与管理页 18 个：`Portal*`、`Favorites*`、`Notifications*`、`AccountSettings*`、`Login/Register`、`Governance*`、`Review*`、`RelationReview*`、`SubmissionQueue*`、`Ingestion*`、`CitationOps*`、`Audit*`、`Ops*`、`Announcement*`、`Todos*`；`tests/ui/` | 直接使用 `DESIGN.md` 第 6 节约定的 `--cn-*` 变量与 `.cn-table`/`.cn-badge` 规范并行改造门户与后台页（后台表格页结构统一、可高度复用）；补齐空态/错误态与 `tests/ui` 回归用例 | 在上线环境执行全站浏览器端到端回归走查 |
| **成员 5** | 总控 PM/QA + DevOps | `docs/course/`<br>`.github/workflows/`<br>`ops/deploy/`、`ops/compose/`、`compose.yaml` | 取回 2026-11-11 定稿 ZIP 核对 69 AC 并拆解 Issue；把控 PR 评审与 CI 7-Job；编写 Prometheus + Grafana 监控编排并在本地 Docker 验证；协助团队本地 JDK 21/Docker 环境排障 | 主导高配服务器初始化（`install-server.sh` + `install-web-sync.sh`）、配置 Secrets 跑通 `cd-deploy` 与备份演练 |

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
