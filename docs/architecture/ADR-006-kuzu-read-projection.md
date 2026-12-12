# ADR-006 以 Kùzu 承载可重建公开读投影

> 本文保留 Kùzu 0.11.3 的架构和实测记录。当前嵌入式图引擎与快照迁移见 [ADR-008](ADR-008-ladybugdb-read-projection.md)。

依据为用户选定的 ad.pdf、课程任务书、需求分析报告的公开资格与逐跳证据约束，以及现有 Core / Ingestion / Query 数据归属。三阶段设计材料中的独立 Neo4j 实例、低峰批量发布属于旧实现方案。实施阶段采用 Core 和 Ingestion 各自的 PostgreSQL 库，以及由 Query 独占的 Kùzu 派生投影。现有 PostgreSQL 读模型和 Neo4j 路由在迁移期间提供对照与回退。

## 现状与取舍

- Core 已在本地事务提交权威数据和 Outbox。Ingestion 已有任务、暂存、限速和交接。Query 已有 Inbox、公开水位和 PostgreSQL 重建能力。保留这些经过业务编码的边界。
- 当前成果检索执行精确计数、受限 OFFSET 和多次 SQL。合作网络按层扩边并受节点、边和时间预算限制。Neo4j 可选路径依赖 PostgreSQL 投影和回填水位，两个读引擎增加磁盘占用与同步开销。
- Kùzu 单实例提供列式图存储、全文索引和 Parquet 批量导入。上游处于归档状态，固定 0.11.3 并保留可从 PostgreSQL 和 Parquet 重建的退出路径。一个库文件只有一个写所有者。扩容时可共享只读快照文件，动态增量仍由单写者协调。
- 构建端与服务端使用相同引擎版本（Kùzu 0.11.3）。跨 CPU 架构（ARM64 到 x86_64）只传送 Zstd Parquet 与逻辑数据库备份，同架构（x86_64 到 x86_64，如离线 256 GiB 建库机到华为云压测机）可直接挂载预构建的 `projection.kuzu` 成品快照。120 MB 约等于每条记录 10 bit，亿级 Bloom 在该空间下作为按版本构建的辅助结构，完整性未确认时跳过预筛选。

## 规模实测数据与架构定稿（2026-12-05 实测修正）

以下实测直接替代初版 `ad.pdf` 中“200 GiB 数据盘、落盘 95–110 GB、5–6 分钟建索引”的未实测估算，并严格区分真实数据（`REAL`）与校准容量压测集（`SIMULATED`）：

1. **Ortus 500 万真实论文（`REAL`，4 核 ARM64 / 23.4 GiB RAM，含 1,079 万学者、2,290 万合著边、676 万闭环引用边，瘦身 Parquet `1.51 GB`）**：
   - 纯图四表 `COPY` + `RECONCILE` 仅耗时 **63 秒**，落盘 **`5.68 GB`**（`Work` 4.35 GB、`Scholar` 0.80 GB、`Authored` 0.40 GB ≈ 18.8 B/边、`Cites` 0.13 GB ≈ 20.6 B/边）。
   - **双列 `title + abstract_text` FTS**：`buf=10 GiB` 直接 OOM；`buf=16 GiB` 耗时 **519 秒**（FTS 占 456 秒），稳态成品 **`15.81 GB`**（峰值增量 `15.83 GB`，FTS 净占 `10.13 GB` = 64.1%），峰值宿主机内存 **`21.67 GiB`**。
   - **仅 `title` FTS（`-Dkuzu.fts.columns=title`，摘要仍存库展示）**：`buf=10 GiB` 一次通过，总耗时 **164 秒**（FTS 仅 97 秒，提速 4.7 倍），稳态成品 **`8.48 GB`**（-46.4%），峰值内存 **`11.73 GiB`**。
2. **AICS 256 GiB `x86_64` 离线建库机（16 核）`5M → 20M → 40M` FTS 内存与落盘曲线（`SIMULATED`，按真实样本 23.27% 摘要率校准，监测 cgroup 不可回收 `anon/RSS` 峰值）**：
   - **仅 `title` FTS（严格线性 `~1.96 GB RAM / 100 万篇`）**：`5M` → `5.71 GB` 盘 / `10.12 GB` RAM（29s）；`20M`（16 核 `buf=64G`）→ `22.85 GB` 盘 / `39.67 GB` RAM（103s）；`20M`（4 核紧缓冲 `buf=32G`）→ `22.76 GB` 盘 / `38.09 GB` RAM（221s）；`40M`（16 核 `buf=140G`）→ `45.84 GB` 盘 / `78.33 GB` RAM（207s）。
   - **双列 `title + abstract_text` FTS（`~5.3–6.6 GB RAM / 100 万篇`）**：`5M` → `12.51 GB` 盘 / `32.73 GB` RAM（100s）；`20M`（4 核 `buf=64G`）→ `49.93 GB` 盘 / `106.58 GB` RAM（825s）；`20M`（16 核 `buf=120G`）→ `50.18 GB` 盘 / `131.71 GB` RAM（341s）。
   - **外推 1 亿全量建库边界**：Kùzu 0.11.3 在 `CREATE_FTS_INDEX` 期间会在缓冲池之外分配大量 C++ 倒排词表内存，**64 GiB 华为云在线机无法本机完成 1 亿全量 FTS 建库**；**双列 FTS 1 亿全量需 `530–650 GB` 内存**（256 GiB 建库机亦会 OOM），而 **仅 `title` FTS 1 亿全量仅需 `~190–205 GB` 内存、16 核约 `12–18 分钟`**，恰好落在 256 GiB `x86_64` 离线建库机安全区内。
3. **双卡寒武纪 MLU370 真实论文向量编码（`REAL`）**：
   - 使用 `BAAI/bge-small-en-v1.5`（384 维 `float32`，融合 `title + abstract_text`）对 **2,378,396 篇**高被引真实论文（全库 Top 200 万 ∪ 5M Top 50 万）完成 FP16 编码，耗时 **722 秒（3,294 篇/秒）**，产出 48 个 Zstd Parquet 分片共 **`3.20 GiB`**。
   - 另在 237.8 万 × 384 维 HNSW 建库中证实 `cache_embeddings := false` 耗时过长（>61 分钟），已将 `KuzuSnapshotBuilder` 扩展为支持 `-Dkuzu.vector.cacheEmbeddings=true`（256 GiB 离线建库时仅多占 ~3.5 GB 内存以换取大幅提速）。
4. **最终生产拓扑与资源定稿**：
   - **离线建库（x86_64 256 GiB 内存 + 2 TB 持久卷）**：构建 **1 亿全量 `仅 title` BM25 + 1 亿合著/引用图（含全库 `scale_v1` 10–13 亿闭环 `Cites` 边）+ Top 200 万摘要融合 384 维 HNSW**，成品 `projection.kuzu` 稳态体积约 **`170–195 GB`**（1 亿 `Work+title FTS` ~115 GB + `Scholar/Authored/Cites` ~50–70 GB + 200 万 HNSW ~5 GB）。
   - **在线服务（华为云同架构 `x86_64` 只读挂载 + 日常增量回放）**：
     - 数据盘：**单代模式推荐 `350–400 GB` 极速型 SSD**（稳态总占用含 PG/Redis/日志约 `235–275 GB`，满足 80% 安全水位；若需本机蓝绿双快照并存则配 `600 GB`）。
     - 内存：因全量建库已离线剥离，在线服务支持 **32 GiB 经济配置**（见 `ops/compose/compose.huawei-32g.yaml`：Kùzu 14 GiB + Redis 4 GiB + PG 2.5 GiB + 三服务 4.5 GiB + 监控 1.5 GiB + 系统余量 5.5 GiB）或原 **64 GiB 高配**（Kùzu 26 GiB + 双 Redis 14 GiB），均无需承载全量建索引峰值。
5. **2026-12-06 1 亿全量真库实测修正（取代上文外推估算）**：
   - **3 阶段分 JVM 离线建库实测**（AICS 30574，16 vCPU / 256 GiB RAM / 1000G NFS PVC，`build-tables` → `build-fts` → `build-finalize`，防单 JVM 跨阶段碎片堆积与 `/tmp` 驱逐）：
     - 精确对账（`generation=full-100m-real`，`revision=1`，`dataNature=REAL`）：`Work` **`100,397,695`**、`Scholar` **`64,563,243`**、`Authored` **`355,568,064`**、`Cites` **`992,170,085`**、`WorkEmbedding` **`2,378,396`**（384d HNSW `cache_embeddings=true`）；
     - 总耗时 **`50 分 44 秒`**（建表 `619.5s` + `title` FTS `1,553.5s` + HNSW 定稿 `814.2s` + 发布 `7s`），cgroup `anon` 峰值 **`157.52 GiB`**，成品单文件 `projection.kuzu` 实际占盘 **`244 GiB`**（高于此前 170–195 GB 外推，主因是 9.92 亿引用边与完整 `title` FTS 倒排）。
   - **查询链路调优与 64 GiB 限额实测**（`perf/kuzu-100m-query-tuning`，限制 `-Xmx4g` + Kùzu 缓冲池 `24 GiB` + `8` 线程，实测进程峰值 **`VmHWM = 17.78 GiB`**）：
     - 修复 `KuzuNativeShortestPath`、`KuzuCollaborationRepository`、`KuzuVectorIndex` 三处 `WITH` 后动态主键退化全表扫，以及 `KuzuCitationIndex`、`KuzuWorkLookup`、`KuzuAnalyticsQuery` 与 `KuzuSnapshots` 快慢车道信号量隔离与 FTS `TOP := $top` + 两段式主键回查；
     - 效果：最短路径 **`115.6s / OOM → 0.86s`**（134×）、2 跳引用 **`35.5s → 0.78s`**（热态 45×）、HNSW 向量 **`11.41 ms`**、完整详情 **`11.06 ms`**、`overview` **`1.62s`（缓存 `<1 ms`）**、10 并发混合 **`10/10` 零失败**；
     - 为进一步将 1 亿篇高频泛词与年份复合检索压入 `P95 ≤ 500 ms` 验收红线，详见后续决策 [ADR-007（伴生嵌入式 Apache Lucene 10）](ADR-007-embedded-lucene-search-index.md)（1 亿篇热查 `4–50 ms`、伴生盘占 `16 GiB`、进程 `VmHWM=12.95 GiB`）。

## 已定义的首批契约

从同一个 Query PostgreSQL 已发布事务快照导出 `works/`、`scholars/` 和 `authorships/` 的 Zstd Parquet 分片，列定义见[运维说明](../ops/kuzu-read-projection.md)。导出端仅读，产物仅含公开生效元数据和合格论文作者关系。构建端对账后在独立目录关闭写句柄，再原子替换活动指针。来源异常或索引创建失败时，现有活动指针继续可用。旧目录留作对账和回滚，由运维在确认无读者后回收。

内部与独立公开 BM25 入口校验 Core 公开水位，并与活动 PostgreSQL 投影的 generation 和 publishedRevision 严格一致。索引未就绪、切换期间版本不符或失去权威校验时返回拒绝。一个请求持有一个只读句柄直到查询结果完全读出。向量分片可为同一快照构建 HNSW，内部近邻查询按模型和维度校验。无成果变更时可同事务推进向量水位，涉及成果变更时旧向量停止服务。新搜索规则待与课程 SPEC 和现有 API 对照后再切换既有入口。

## 增量回放

迁移 V8 在 Query 的应用事务内捕获受影响成果 ID，记录与 Inbox 处理状态和发布水位一起提交。重建和手工导入没有连续修订记录，遇到换代或捕获缺口需使用对应版本的全量快照。增量读取在 PostgreSQL 同一只读事务内检查修订连续性和变更数量，并读取目标版本的成果与合格署名。Kùzu 在同一事务更新成果、署名、全文索引和投影水位。读事务固定自己的快照并二次校验版本，避免增量提交与查询交错。

增量模式由单个 Query 进程打开活动数据库的写句柄，继续使用独立目录构建下一代。默认仍以只读方式打开现有快照。捕获缺口、代号变化、修订过多或成果变更过多都必须重新生成基线。回放失败保留已提交水位并可重试。迁移期间持续保留 PostgreSQL 读侧用于对照与回退。

首批接收数据组 Zstd Parquet 和 JSON 清单，在 Core 进行去重、许可与资格判断后通过 Outbox 生成公开投影。清单内来源行数与公开成果数分别对账。Query 数据盘只规划单代 Kùzu；构建下一代使用独立盘或维护窗口和 PostgreSQL 回退。向量索引留作扩展示例，仅选同一引用计数来源下最高被引的 100–200 万篇真实公开论文，向量候选和搜索投影使用同一水位。

## 实施顺序与验收

| 阶段 | 交付与验收 |
| --- | --- |
| 1. 快照与双跑 | 固定 Kùzu 版本、只读导出、Zstd Parquet、BM25、原子发布和内部搜索对照。验证旧水位拒绝、不同代拒绝、导入失败不切换、切换不中断已持有旧句柄的读取。 |
| 2. 增量与公开查询切换 | 迁移 Query Inbox、发布状态、派生检索与统计。单写按连续修订幂等回放，隔离毒事件，恢复与蓝绿切换同水位对账。逐项对照成果、学者、分面、统计、合作路径与证据，再移除对 PostgreSQL 读模型的运行依赖。原生最短路径实测筛选、并列路径、作者超级节点和超限状态，引用路由另按方向与逐跳 Top-K 配额验收。 |
| 3. 流量与成本 | 上线水位版本化游标、有界 L1 与独立 Redis 6380 缓存，6379 服务会话。读前保持 Core 权威校验。验证异常回源预算、正反用例与热词流量。对已授权且来源允许的外部全文入口使用 302。 |
| 4. 审核辅助与恢复 | Core 对私有 S3 证明材料继续实施对象鉴权和到期清理。SMTP 从事务后持久任务投递，压测用关闭模式。RapidOCR 与 Ollama 仅输出带来源的审核建议，保留人工核验和授权。按 PostgreSQL 逻辑备份、水位记录与材料对账完成异地恢复。 |
| 5. 规模验证与交付 | Oracle ARM64 先行联调，目标云节点按授权使用同可用区独立 k6 发压机。依次测小样本、10 万真实增量、百万联调、500 万可检索成果／100 并发，并另外验证亿级数据／万并发工程目标。记录并发连接、实际请求率、查询样本、P50/P95/P99、失败率、投影滞后、峰值内存和磁盘，分开报告 REAL / SIMULATED / MIXED，使用 Prometheus、Grafana 和 Alertmanager 留存证据，通过 GitHub Actions（`.github/workflows/ci.yml` 与 `.github/workflows/deploy.yml`）提交 CI/CD 流程证据。 |

无需迁移已有 Flyway 版本。首批只启用内部对照入口，关闭 `CN_KUZU_ENABLED` 可停用在线 Kùzu 查询。切换公开流量前保留既有路由，待规则、数据、故障恢复和资源验收通过后再安排旧读模型退役。

课程定稿索引记录 SRS V2.1、SPEC 及 69 条 AC 的原件哈希。仓库内需求分析报告与索引吻合。完整 SRS/SPEC 尚未随当前工作区提供，后续公开接口排序或统计语义改动需要逐条核验原件。

## 当前切换边界与最新状态

- Query 继续保留 PostgreSQL 读模型与 Inbox 作为对照与回退基准；Kùzu 侧已完成单代快照、增量回放、BM25 游标分页、年份筛选、Redis Bloom、开放全文 URL 前缀压缩（`KuzuUrlCodec`）、多跳引用 Top-K（`Cites` + `KuzuCitationIndex`）、原生 `ALL SHORTEST` 合作路径可选加速（`CN_KUZU_NATIVE_SHORTEST_ENABLED`）、公开分面与统计概览（`/indexed-facets`、`/indexed-overview`）及受控增量向量刷新接口（`/internal/v1/maintenance/kuzu/vectors/incremental`）。
- Core 侧已完成开放全文 302 复核跳转、OCI S3 路径风格 SigV4 认领材料读写与到期清理（`S3ObjectStore`、`ClaimEvidenceRetentionSweeper`）、跨架构 S3 逻辑备份脚本（`ops/backup/s3-backup.py`）、账号已验证邮箱绑定与事务内异步 QQ SMTP 认领回执（`V24`、`AccountEmailService`、`EmailOutboxWorker`），以及仅提供带来源建议（`advisoryOnly=true`）的 RapidOCR 与 Ollama 审核辅助服务。
- 运维与交付侧已补齐 401/403 与 5xx/P95 告警规则、Alertmanager 邮件模板，并统一收口至 GitHub Actions（`.github/workflows/ci.yml` 新增 `kuzu-and-ops-smoke` 门禁，`.github/workflows/deploy.yml` 手动审批发布同步携带新运维脚本）。正式规模压测（500 万/100 并发与亿级/万并发独立 k6 发压）与生产外发告警路由待目标压测环境就绪后实测验收。
