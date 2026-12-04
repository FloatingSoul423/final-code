# 5 人具体分工与分阶段验收手册（CognitaNexus Final）

> 适用仓库：`https://github.com/FloatingSoul423/final-code.git`（`main` 分支）｜更新日期：2026-12-04
>
> 配套文档：[DESIGN.md](../DESIGN.md)（Perplexity 视觉与 CSS 契约）、[PARALLEL_COLLABORATION_SPEC.md](PARALLEL_COLLABORATION_SPEC.md)（防冲突协作规则）、[TECH_PLAN_AND_TODO.md](TECH_PLAN_AND_TODO.md)（技术栈与资源配额）

---

## 一、 5 名成员具体任务包（每人约 20% 工作量）

> **认领方法**：在下方填入真实姓名/GitHub ID，直接按对应分支名从 `main` 拉分支开发。

### 成员 1（后端 A：身份、门户与通知）— 负责人：`待填`
- **主责范围**：`services/core-service/.../identity/`、`.../portal/`、`.../notification/`（约 12 个 Controller）
- **具体任务**：
  1. 对照 69 AC 检查注册/登录/账号注销、学者档案、认领审核、成果投稿、站内通知的权限与状态机边界（`401/403/404`、幂等键、事务边界）。
  2. 新增异步认领审核回执邮件通知（QQ SMTP / 通用 SMTP，必须带 `SMTP_ENABLED=false` 开关防止压测触发频控）。
  3. 补齐对应单元测试（行覆盖率 $\ge 80\%$）与 `*IT` 数据库集成测试。
  4. *（余力扩展）* 在认领证明上传链路预留轻量 `RapidOCR` 字段预提取接口（不阻塞人工审核）。
- **分支**：`feat/core-identity-portal`、`feat/core-smtp-notify`

### 成员 2（后端 B：目录、治理与采集）— 负责人：`待填`
- **主责范围**：`services/core-service/.../catalog/`、`.../governance/`、`.../integrity/`、`.../taxonomy/`（约 14 个 Controller）+ `services/ingestion-service/`
- **具体任务**：
  1. 对照 69 AC 检查成果目录、引文与导出、收藏/相关成果、纠错治理、诚信审计与学科分类的边界及对象级授权。
  2. 完善 `ingestion-service` 真实学术源（Crossref / OpenAlex 等）增量采集适配器、`Retry-After` 限流退避与有限重试。
  3. 严守 `REAL / SIMULATED / MIXED` 数据口径与治理积压清理，补齐单元测试（$\ge 80\%$）与 `*IT`。
- **分支**：`feat/core-catalog-gov`、`feat/ingestion-incremental`

### 成员 3（后端 C：检索、图网络、压测与监控指标）— 负责人：`待填`
- **主责范围**：`services/query-service/`（7 个 Controller）+ `ops/perf/` + `tests/perf/`
- **具体任务**：
  1. 评审并打磨 `ADR-005`（Neo4j 5.26 可选图投影），验证 Outbox/Inbox 重复、乱序、迟到与发布水位一致。
  2. 完善热点趋势、主题洞察、合作网络与最短路径逐跳证据接口及过滤边界。
  3. 编写并本地小样本跑通 k6 混合压测脚本与 Zstd Parquet / 批量种子导入脚本，暴露 Actuator/Prometheus 指标。
- **分支**：`feat/query-graph-polish`、`feat/perf-k6-seed`

### 成员 4（前端 A：全站骨架 + 核心前台与个人门户，13 页）— 负责人：`待填`
- **主责范围**：`frontend/src/styles.css`、`App.vue`、`router/` + 8 个公共页 + 5 个个人门户页
- **具体任务**：
  1. 按 `DESIGN.md` 第 6 节落地 `--cn-*` CSS tokens、左侧窄导航栏与居中大检索框骨架。
  2. 完成 8 个公共页改版：`HomeView`、`SearchView`、`AchievementDetailView`、`ScholarDetailView`、`NetworkView`、`HotspotView`、`TopicInsightView`、`OrganizationView`。
  3. 完成 5 个登录与个人门户页改版：`LoginView`、`RegisterView`、`PortalView`、`FavoritesView`、`NotificationsView`。
  4. 保证 `npm run typecheck && npm run build && npm test` 全绿。
- **分支**：`feat/ui-perplexity-shell`、`feat/ui-public-portal`

### 成员 5（前端 B：后台与设置 14 页 + UI 测试 + 总控/上线）— 负责人：`待填`
- **主责范围**：14 个门户设置与后台页 + `tests/ui/` + `docs/course/` + `.github/workflows/` + `ops/deploy/`
- **具体任务**：
  1. 复用 `.cn-table` / `.cn-badge` 规范并行改造 14 页：`AccountSettingsView`、`PortalSubmissionsView`、`PortalContributionsView`、`GovernanceView`、`ReviewView`、`RelationReviewView`、`SubmissionQueueView`、`IngestionView`、`CitationOpsView`、`AuditView`、`OpsView`、`AnnouncementView`、`TodosView`、`NotFoundView`。
  2. 补齐空态/错误态/权限提示与 `tests/ui/` 浏览器回归用例。
  3. 统筹 69 AC 核对建 Issue、把关 PR 评审与 CI 7-Job、准备 Prometheus + Grafana 监控编排，并在**最后两周**主导高配服务器上云（`cd-deploy` + 备份演练）。
- **分支**：`feat/ui-admin-tables`、`chore/ci-monitoring-cd`

---

## 二、 整体工作 4 阶段与验收标准

### 阶段 1：基线对齐与骨架冻结（第 1 周前半｜纯本地）
- **目标**：全员环境跑通、需求缺口明确、前端样式契约落地，解除一切并行阻塞。
- **验收内容（全部打勾方可进入下一阶段）**：
  - [ ] 5 名成员本机均拉通 `main` 分支，具备 JDK 21 / Node 22 / Docker 环境，能本地运行 `./mvnw -B verify` 与 `npm run build && npm test`。
  - [ ] 成员 5 取回 2026-11-11《软件系统分析与设计.zip》原件并校验 SHA-256，完成 69 条 AC 逐条差距登记并创建 GitHub Issues。
  - [ ] 成员 4 合入 `styles.css`（`--cn-*` tokens）与左侧导航基础骨架到 `main`。
  - [ ] GitHub Actions `ci.yml` 7 个 Job 在 `main` 上保持全绿。

### 阶段 2：核心功能补齐与界面并行开发（第 1 周后半 ～ 倒数第 3 周｜本地 + CI）
- **目标**：前后端并行把规划功能全部做完，通过单元测试、集成测试与接口契约测试。
- **验收内容**：
  - [ ] **后端质量门禁**：`core`、`ingestion`、`query` 新增/补齐功能合入 `main`，`./mvnw -B verify` 与真实 PostgreSQL `*IT`（含 `ProjectionRecoveryIT`、`SearchSnapshotIT`、`Neo4jSchemaIT`、`NetworkGraphQueryIT`）全部通过，JaCoCo 行覆盖率 $\ge 80\%$。
  - [ ] **邮件与采集闭环**：异步 SMTP 邮件回执（`SMTP_ENABLED` 开关）与增量采集限流退避通过本地/Mock 验证。
  - [ ] **前端全面改版**：27 个 Vue 页面全部按 `DESIGN.md`（Perplexity 风格）完成视觉与交互升级，空态/错误态/权限提示完整，`npm run typecheck && npm run build && npm test` 全绿。
  - [ ] **压测与监控准备**：k6 混合压测脚本、Zstd Parquet 灌库脚本、Prometheus + Grafana 编排文件在本地小样本验证通过。

### 阶段 3：高配服务器上云部署与全量压测（倒数第 2 周｜云端高配环境）
- **目标**：启用高配云服务器，跑通自动化部署、全量数据灌库、高并发压测与实时监控。
- **验收内容**：
  - [ ] **服务器与 CD 打通**：以一次 `root` 完成 `install-server.sh` 与 `install-web-sync.sh buaa` 初始化；配置 GitHub Secrets（`CN_SSH_HOST` / `USER` / `PORT` / `KEY`）与 `production` Environment；手动触发 `cd-deploy` 全绿上线。
  - [ ] **外网冒烟全通**：`http://<服务器IP>/`、`/core/actuator/health`、`/query/api/v1/public/search/achievements?page=1&size=1` 均返回 HTTP 200。
  - [ ] **大规模性能验收**：完成 10 万 → 100 万（按高配机能力冲刺 500 万）数据导入，输出 PG vs Neo4j 合作网络 P95/P99、吞吐量与资源占用压测报告。
  - [ ] **可观测性上线**：Prometheus + Grafana 面板正常采集延迟、Inbox 水位滞后、错误率并验证告警触发。

### 阶段 4：端到端验收、备份演练与终稿交付（最后 1 周｜收尾归档）
- **目标**：确保系统可演示、可恢复、可追溯，满足课程全部提交与答辩要求。
- **验收内容**：
  - [ ] **全站 UI 回归走查**：成员 5 在线上环境跑通 `tests/ui/` 并完成 6 类核心场景（检索、详情引文、学者认领、投稿审核、合作网络、治理运维）人工走查。
  - [ ] **备份与恢复演练**：执行一次 `pg-backup.sh` 逻辑备份，并在独立测试库完成恢复与数据量对账，留存演练记录到 `reports/`。
  - [ ] **69 条 AC 终验**：成员 5 逐条核对 69 条 AC 线上实测证据，标注已完成项与边界说明。
  - [ ] **课程交付归档**：检查仓库无任何 `.env`/密码/私钥/个人隐私材料泄露，整理答辩 PPT、系统演示账号（仅演示环境）与最终提交压缩包。
