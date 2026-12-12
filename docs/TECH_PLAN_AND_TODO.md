# CognitaNexus 下一阶段总体改进方案（视觉重塑 + 高并发加固 + 69 AC 闭环）

> 更新日期：2026-12-06｜基准版本：`https://github.com/FloatingSoul423/final-code.git`（`main` @ `f504d44`）  
> 配套文档：[DESIGN.md](../DESIGN.md)（含第 7 节去土味六条铁律）｜[TEAM_DIVISION_AND_PHASES.md](TEAM_DIVISION_AND_PHASES.md)（5 人均摊分工表）｜[ADR-006](architecture/ADR-006-kuzu-read-projection.md)

---

## 一、 现状定位：为什么需要这份改进方案？

PR #1（`f504d44`）已完成后端重型能力底座（Kùzu 0.11.3 读投影、S3 私有桶证明存储、异步 QQ SMTP 邮件箱、RapidOCR/Ollama 辅助、302 全文跳转、Prometheus/Grafana 编排及课程全套定稿文档入库）。当前项目的短板已非常清晰地集中在 **四大方向**：

1. **前端颜值严重拖后腿（头号显性短板）**：新旧两套 CSS（2614 行）强行缝合，Windows 下标题退化为锯齿老宋体 `SimSun`，侧边栏用 `◎❖⌕` 杂符冒充图标，首页出现“双搜索框 + 全宽警告条 + 免责声明大段文字”堆砌，且 28 个页面中仍有 21 页停留在老旧后台样式，检索入口分裂为 `/search` 与 `/indexed` 两个菜单。
2. **CI 门禁与自动化回归断层**：GitHub Actions 第 7 个 Job（`Kuzu & Ops Smoke`）因 `apt-get` 退出码 `100` 处于红灯，导致新增单测与 `kuzu-isolated-smoke.py` 未在 CI 跑通；前端 DOM 变动后 `tests/ui/*.mjs` 9 个巡检脚本未同步，新增后端接口缺 `smoke-*` 契约脚本。
3. **高并发与业务细节最后一公里**：`PublicBarrierGuard` 每次公开请求仍同步跨进程调 `core` 并查库（500 并发下必成瓶颈），连接池仍停留在 `12`/`16`；治理台改判（rebase）承接候选沉底、PG 全量重建无跳变重试、四类成果（`FR16`）非论文样本与 SPEC `T01–T36` 固定样例自动化尚未收口。
4. **交付合规与云端实测待闭环**：公开仓库含实名过程文档需转 Private 或脱敏；3 张 UML 图源待对齐；69 条 AC 全处于 `NOT RUN`，待最后两周高配云主机压测与异地恢复演练翻绿。

---

## 二、 四大专项改进方案（How We Fix It）

### 专项 A：前端「真·Perplexity」视觉重塑方案（解决“丑”与割裂）
1. **重构设计底座（`styles.css` + `CnIcon.vue` + `SearchComposer.vue`）**
   - 清理旧 `.panel-head` 灰底表头与 `.metric` `2px` 粗灰顶边线，移除 `SimSun` 兜底，换用现代学术衬线/无衬线字体栈；
   - 新增零依赖单线矢量图标组件 `CnIcon.vue`（`1.5px` 描边），全站替换 Unicode 杂符；
   - 封装真正的**双层圆角 `SearchComposer.vue`**（上层宽敞输入，下层左放「全部成果 / Kùzu 极速全文 / 语义向量 / 找学者 / 年份」胶囊，右放圆形提交箭头按钮与微阴影）。
2. **净化全局外壳与首页（`App.vue` + `HomeView.vue`）**
   - 首页路由下自动隐藏顶栏搜索框，消除“双搜索框打架”，首屏留白聚焦单一 Composer + 精选学术探索词条；
   - 顶栏常驻黄/红全宽横幅改为右上角克制的「口径 & 水位状态胶囊」（点击展开详情卡片）；
   - 左侧栏折叠收纳 9 个运维后台项（普通访客/学者界面保持极致清爽），合并「500万索引库」与「成果检索」为统一入口。
3. **全站 28 个视图分批视觉对齐**
   - **公共发现组（8 页）**：统一衬线文献标题、作者折叠列表（`AuthorList`）、引文弹窗（`CitationCopyModal`）、浅白网络画布与 `tabular-nums` 统计卡片；
   - **认证与学者工作台（9 页）**：居中精简登录注册卡片、分步式认领证明上传与进度时间轴、干净的通知/收藏流；
   - **治理与系统运维台（11 页）**：统一无竖线现代数据宽表（`.cn-data-table`），在 `OpsView` 补齐 Kùzu 快照/增量水位/Bloom/向量状态面板，在 `GovernanceView` 补齐承接候选筛选与 AI 辅助建议对照卡。

### 专项 B：CI 8/8 全绿与自动化测试闭环方案
1. **CI `Kuzu & Ops Smoke` 止血**：改用 GitHub Actions 标准 `services: postgres:16-alpine` 容器替代脆弱的 `sudo apt-get install postgresql-16`，确保 Kùzu/S3/SMTP/AI 专项单测与 `kuzu-isolated-smoke.py` 在每次 push/PR 中真实跑绿；升级弃用的 Actions 版本。
2. **三层自动化回归补齐**：
   - **JUnit 规则层**：将 SPEC 书面固定样例 `T01–T36` 全部编码为参数化单元测试（绑定 `FR03~FR15`）；
   - **API 契约层**：新增 `smoke-kuzu-search.py`、`smoke-email-smtp.py`、`smoke-ai-assist.py` 并跑通 `tests/api/run-all.sh`；
   - **UI 巡检层**：更新 `tests/ui/*.mjs` 全部 9 个脚本适配新 Perplexity DOM，保证零死链、零失效控件。

### 专项 C：500 并发高吞吐加固与业务痛点清零方案
1. **公开水位屏障零放大改造（不牺牲撤权线性化）**：
   - `core-service`：`/internal/v1/public-barrier` 改读内存 `AtomicReference` 快照（仅在 Outbox/撤权写事务提交时推进），实现 **0 SQL** 微秒级响应；
   - `query-service`：`PublicBarrierGuard` 引入 **In-flight Singleflight（`CompletableFuture` 飞途合并）** + HTTP Keep-Alive 连接池，使同一毫秒内 500 个并发查询共享 1 次屏障核验，既保证**零过期缓存**，又彻底消除内部 RPC 风暴；
   - 将 Hikari（压测期 `64–96`）、Tomcat（`600`）、Lettuce（`64`）全面环境变量化。
2. **遗留业务缺口收口**：
   - `GovernanceController` 增加 `sort=updatedAt` 与 `rebasedOnly` 筛选，解决改判承接候选沉底不可见问题；
   - `MaintenanceController` 增加 PG 全量投影重建遇并发修订跳变的自动退避重试；
   - 核查四类成果（论文/专利/项目/获奖 `FR16`）多源合规样本及 `FR12`（四类合格共同成果建边）与 `IN01`（仅论文子图最短路径）实现与 UML 图源的一致性。

### 专项 D：最后两周云端部署、规模压测与交付归档方案
1. **前期不启云主机**，全部在本地与 GitHub Actions CI 完成上述 A/B/C 三大专项；
2. **倒数第 2 周**：拉起高配业务主机（32G `compose.huawei-32g.yaml` 或 64G 配置，挂载按 [ADR-008](architecture/ADR-008-ladybugdb-read-projection.md) 预构建的 `projection.lbug` 快照与 Redis Bloom）+ 同可用区独立 `k6` 发压机，执行 `cd-deploy` 上线、**≥500 万去重成果 / 100～500+ 并发**压测（`load-kuzu.js` & `load.mjs`）及 Prometheus/Grafana/Alertmanager 告警留证；
3. **最后 1 周**：执行 `s3-backup.py` + `restore-drill.sh` 异地恢复对账，将 69 条 AC 从 `NOT RUN` 全部填入实测证据，完成双组成员签认打包。
