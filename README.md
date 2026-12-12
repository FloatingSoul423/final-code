# CognitaNexus 学术成果分享平台

学术成果的采集、去重治理、学者认领、检索、统计和合作网络平台。**本仓库以工程实施为主。课程文档以 2026-11-11 提供的《软件系统分析与设计.zip》为定稿依据；公开发布前需筛选其中涉及个人信息的附件。参见 [定稿目录说明](docs/README.md)。**

## 当前状态与架构摘要

- **三服务 + 独立数据所有权**：后端为 Java 21 / Spring Boot 3.5 / Maven，包含 `core-service`（`:8081`）、`ingestion-service`（`:8082`）、`query-service`（`:8083`）三个可独立部署单元；前端为 Vue 3 / TypeScript / Vite。
- **数据层与读投影**：
  - **事实权威**：PostgreSQL 16（`core_db`、`ingestion_db`、`query_db` 严格分库分账号），跨服务采用 Outbox / Inbox 幂等同步；Redis 仅用于会话（`:6379`）与可丢弃派生缓存（`:6380`）。
  - **亿级公开读投影（[ADR-006](docs/architecture/ADR-006-kuzu-read-projection.md) + [ADR-007](docs/architecture/ADR-007-embedded-lucene-search-index.md) + [ADR-008](docs/architecture/ADR-008-ladybugdb-read-projection.md)）**：`query-service` 内嵌 **LadybugDB 0.23.0**（图存储、多跳引用 Top-K、原生最短路径、238 万 HNSW 语义检索、分面概览与 BM25 回退）与可选伴生 **Apache Lucene 10**（`CN_KUZU_LUCENE_ENABLED=true`，Block-Max WAND + BKD Tree 毫秒级全文与复合过滤），共享同一快照目录、`active` 原子指针与 Core 公开屏障，支持一键开关逐级回退至 LadybugDB FTS / PostgreSQL。
  - **审核与语义辅助（`advisoryOnly=true`）**：`ops/ai/` 提供纯 CPU 运行的 `RapidOCR`（PP-OCRv4 ONNX）、`fastembed`（`BAAI/bge-small-en-v1.5`）及私有 `Ollama`（`qwen2.5:7b`）辅助服务，绝不替代人工授权或自动合并。
- **事实与目标边界**：
  - R1–R7 是逻辑能力编号，不是七个微服务；华为云目标拓扑见 [华为云部署准备](docs/ops/huaweicloud-migration-prep.md)，尚未在华为云正式下单上线前不得声称“已云上验收”。
  - **Kùzu 0.11.3 历史离线亿级实测（2026-12-06 至 12-07，AICS 16C/256G/NFS）**：已完成 **100,397,695 篇全真实论文**（`64,563,243` 学者 / `355,568,064` 署名 / `992,170,085` 引用 / `2,378,396` 向量）离线建库（Kùzu `244 GiB` + 伴生 Lucene `16 GiB`），在严格 64 GiB 机器内存预算（`-Xmx4g` + Kùzu `24 GiB`）下验证详情 `11 ms`、HNSW `11.4 ms`、最短路径 `0.86s`、2 跳引用热查 `0.78s`、Lucene 1 亿篇热查 `4.1–52.7 ms`、100 并发稳态无缓存 **`561.5 RPS` / `P95 = 316.11 ms`**、1,000 活跃并发持续 **`883.7 RPS` / 含排队 `E2E P95 = 456.59 ms`**、10,000 活跃并发持续 **`1,822.1 RPS` / 0 错误**、10,000 并发冷缓存热键击穿 `0.13s` 完成（**`77,054.3 RPS`**、Singleflight 精确压至 `50` 次底层查询），详见 [1 亿查询与高并发性能评测报告](docs/ops/kuzu-100m-benchmark-report.md)；华为云本地 SSD 下的端到端 HTTP/k6 压测待上云后执行并归档。

## 开发入口

```bash
git clone https://github.com/CognitaNexus/CognitaNexus.git
cd CognitaNexus
./mvnw -B verify
cd frontend && npm ci && npm run build && npm test
```

部署资产：`compose.yaml`、`ops/compose/`（容器部署与监控/32G 覆盖，见 [ops/compose/README.md](ops/compose/README.md)），`ops/deploy/`（systemd / Nginx 方案）。部署前复制 `.env.example` 为 `.env` 并设置非默认口令、访问令牌；**不要将凭据提交仓库**。

本地启停与只读健康检查：见 [RESTART.md](RESTART.md)；LadybugDB + Lucene 建库与运维手册见 [docs/ops/kuzu-read-projection.md](docs/ops/kuzu-read-projection.md)；容量压测入口见 [tests/perf/README.md](tests/perf/README.md)。

## 主要目录

| 目录 | 用途 |
| --- | --- |
| `services/core-service/` | 账号、授权、认领、成果权威主数据、治理、审计与 AI 审核辅助桥接 |
| `services/ingestion-service/` | 采集源适配器、任务、限速退避与幂等交接 |
| `services/query-service/` | 读投影、检索（LadybugDB + 嵌入式 Lucene 10）、统计、引用图、合作网络与 HNSW 语义检索 |
| `libraries/shared-kernel/` | 跨服务最小共享值对象与契约（零框架依赖） |
| `frontend/` | Vue 3 / TypeScript 用户门户与管理后台 |
| `ops/` | 建库导出脚本、AI 辅助服务、容器拓扑、备份恢复与运维监控 |
| `tests/` | 接口、浏览器与容量并发性能验证（见 [tests/perf/README.md](tests/perf/README.md)） |
| `docs/` | 工程总目录、架构 ADR、规范与部署运维手册，见 [工程文档总目录](docs/README.md) |

## 需求基线与待办

- [课程定稿与架构决策](docs/course/README.md)（[GitHub `course-docs`](https://github.com/CognitaNexus/CognitaNexus/blob/course-docs/docs/README.md)）：2026-11-11 定稿，SRS V2.1（69 条 AC）；旧 [`analysis/s01-s02-69ac`](https://github.com/CognitaNexus/CognitaNexus/tree/analysis/s01-s02-69ac) 分支为历史分析成果（SRS V2.2），不自动覆盖定稿。
- 当前重点收口项：华为云目标机上线挂载并验证 1 亿 LadybugDB + Lucene 快照、同可用区独立发压机完成 100–500 并发稳态 P95 验收与备份恢复演练；具体清单见 [docs/TECH_PLAN_AND_TODO.md](docs/TECH_PLAN_AND_TODO.md)。
- [开发 Issues](https://github.com/CognitaNexus/CognitaNexus/issues)；[分支与 PR 规范](docs/BRANCHING.md)。

**请不要在本仓库发布账号口令、SSH 密钥、原始私有证明材料或生产环境信息。**
