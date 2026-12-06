# 成员 5 任务书：SPEC `T01–T36` 自动化 + 四类成果/UML 核验 + 上云与 69 AC 终验（约占全组 20% 工作量）

> **负责人**：`待填`｜**主阵地**：`core/ingestion` 规则测试 + `docs/course/` + `tests/api/` + `ops/deploy/`  
> **核心追踪表**：[03-现行需求追踪与双组评审闭环.md](../../docs/course/03组-可御风雪可燃冰/03组-可御风雪可燃冰-需求建模成果/05-规范支撑材料/03-现行需求追踪与双组评审闭环.md)
>
> **可直接把本文档发给你的 AI 编程助手作为上下文提示词使用。**

---

## 一、 你的独占文件边界（防冲突红线）

- **你独占负责的文件**：
  - 课程合规与模型同步：`docs/course/`（69 AC 追踪闭环、3 处 UML 图源修正与导出）
  - SPEC 固定样例自动化测试：`services/core-service/src/test/...` 与 `services/ingestion-service/src/test/...` 下新增 `SpecFixedCasesT01ToT36Test` 系列类
  - 新增 API 契约烟测脚本：`tests/api/smoke-email-smtp.py`、`tests/api/smoke-ai-assist.py`（及 `run-all.sh` 全量执行验证）
  - 部署、监控与容灾脚本：`ops/deploy/`、`ops/backup/`（`s3-backup.py`）、`ops/observability/`、`ops/perf/restore-drill.sh`
- **请勿修改（避免与队友冲突）**：
  - 前端 `.vue` 文件（归成员 1/2/3）；
  - `GovernanceController`（归成员 3）与 `query-service` / `ci.yml` 第 7 Job（归成员 4）。

---

## 二、 必须补齐的课程硬性验收缺口

根据 `03-现行需求追踪与双组评审闭环.md` 第 70–83 行的明确记录，当前有以下硬缺口必须在终验前清零：

1. **公开仓库隐私安全**：`docs/course/` 内含组员真实姓名签认、过程记录与问卷答卷 CSV，需第一时间协同仓库管理员将 `FloatingSoul423/final-code` 设为 **Private**（或对公开分支脱敏），并将 `dev` 分支同步至 `main`。
2. **`T01–T36` 书面固定样例尚无机器运行记录**：SPEC 定义了 `T01–T36` 固定输入输出样例（含明确映射的 `T24 → FR15-03`、`T36 → FR15-06`），目前仅停留在文档上，必须落地为 JUnit 自动化断言测试。
3. **3 处 UML 图源仍为 `NOT VERIFIED`**：
   - 基础 `FR12` 合作网络使用**四类合格共同成果**，而 `IN01` 仅使用**共同论文子图**（需修正旧用例图中“仅论文基础网络”措辞）；
   - 认领活动图需具备「申请人 / 系统 / 审核管理员」三泳道，覆盖竞争认领、授权事务失败、争议及待补充；
   - 认领申请状态机与 `Authorship` 关系状态机需明确分离，迁移标签统一为 `事件[守卫]/动作`。
4. **四类成果（`FR16`）与数据源再展示许可合规**：核查论文/专利/科研项目/获奖四类成果全链路，严格核实数据源许可（公开可访问 ≠ 再分发授权；无明确再展示许可的来源严禁直接公开再分发，容量/演示样本显式标 `SIMULATED`）。

---

## 三、 5 张具体任务单（按顺序推进）

1. **`M5-01` [阶段 1｜第 1～3 天] `chore/repo-privacy-and-uml`**
   - 落实仓库 Private 隐私收口与 `dev` 分支同步；按 PlantUML/Graphviz 源文件修正上述 3 处 UML 差异并重新渲染导出（禁止手改生成图）。
2. **`M5-02` [阶段 2] `test/spec-t01-t36-suite`**
   - 对照 `02-SPEC-03组-可御风雪可燃冰.docx` 编写 JUnit 5 参数化测试覆盖全部 **`T01–T36` 固定样例**，确保随 `./mvnw -B verify` 自动运行并留存 JUnit XML 报告，同时保证 `core`、`ingestion`、`query` 三模块行覆盖率均 $\ge 80\%$。
3. **`M5-03` [阶段 2] `feat/fr16-four-types-and-smokes`**
   - 核查专利/项目/获奖在采集、去重、统计、`FR12` 合作边中的闭环与来源合规白名单；新增 `tests/api/smoke-email-smtp.py`（邮箱绑定验证码 + SMTP Mock/投递落表）与 `smoke-ai-assist.py`（S3 `/proofs/` 鉴权代理、到期清理、`advisoryOnly=true` 不自动改判），在本地整栈跑通 `bash tests/api/run-all.sh`。
4. **`M5-04` [阶段 2] `chore/observability-verify`**
   - 本地用 `ops/compose/compose.observability.yaml` 验证 Prometheus 抓取、`kuzu-dashboard.json` 面板与 `kuzu-alerts.yml`（`401/403` 越权突增、5xx、P95 超标、水位滞后）告警规则。
5. **`M5-05` [阶段 3–4｜最后两周] `chore/cloud-deploy-and-69ac`**
   - 主导云主机初始化、配置 GitHub Secrets 跑通手动审批 `cd-deploy`；执行 `s3-backup.py` + `restore-drill.sh` 跨环境异地恢复对账；汇总全组实测证据将 **69 条 AC 从 `NOT RUN` 全部翻绿**，组织双组成员真实补签并完成最终打包。

---

## 四、 本地自检命令（每次提 PR 必跑）

```bash
./mvnw -B verify
bash ops/verify/security-scan.sh
# 本地整栈启动后：
bash tests/api/run-all.sh
```
