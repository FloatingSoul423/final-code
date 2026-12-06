# ADR-007 以伴生嵌入式 Apache Lucene 10 加速亿级全文检索

| 项目 | 内容 |
| --- | --- |
| 日期 | 2026-12-06 |
| 状态 | 已实现并完成本地单测与 AICS 1 亿真库建库/基准验证（待华为云正式 100–500 并发稳态复测） |
| 关联决策 | 承接 [ADR-006](ADR-006-kuzu-read-projection.md)，遵守 [AGENTS.md](../../AGENTS.md) §1 与 [TECH_PLAN_AND_TODO.md](../TECH_PLAN_AND_TODO.md) §2.3 |
| 回退开关 | `CN_KUZU_LUCENE_ENABLED=false`（默认关闭，一键回退 Kùzu FTS） |

## 1. 背景与 1 亿真库实测瓶颈

2026-12-06 在 AICS `x86_64` 节点完成 **100,397,695 篇真实论文**（`64,563,243` 学者 / `355,568,064` 署名 / `992,170,085` 闭环引用 / `2,378,396` 篇 384 维 HNSW 向量，单文件 `244 GiB`）建库，并在 `perf/kuzu-100m-query-tuning` 分支修复 Kùzu 7 项查询链路瓶颈后（严格按 64 GiB 机器预算限制 Kùzu 缓冲池 `24 GiB` + JVM `-Xmx4g` + `8` 线程，实测峰值 `VmHWM=17.78 GiB`）：

- **已达验收目标的链路**：单篇详情 **`11.06 ms`**、HNSW 向量热查 **`11.41 ms`**、合作最短路径 **`864 ms`**、1–2 跳引用热查 **`237–784 ms`**、全库 `overview` 缓存命中 **`<1 ms`**（冷算 `1.62s`）。
- **唯一仍未达标的短板**：Kùzu 0.11.3 内置 FTS 缺少 Block-Max WAND 剪枝与数值范围索引，在 1 亿篇规模下，高频泛词与年份范围未缓存检索仍需 **`1.1–6.8s`**（`"neural network"` `5.21s`、`"machine learning"` `4.86s`、带年份 `2020–2025` `6.53s`），距 `P95 ≤ 500 ms` 与 100–500 并发长尾词验收仍有数量级差距。

## 2. 候选方案对比

| 方案 | 架构影响 | 1 亿索引盘占与内存 | 离线建库耗时 | 一致性与回退 | 结论 |
| --- | --- | --- | --- | --- | --- |
| **A. 嵌入式 Apache Lucene 10（选定）** | 零新增服务/端口，不改三服务部署图；以 JAR 嵌在 `query-service` 内，与 Kùzu 共用快照目录 `<uuid>/` | 实测仅 **`16 GiB`**；靠 OS `MMapDirectory`，JVM 堆仅增 ~300–500 MB | 实测 12 线程仅 **`420.73s`（7 分钟，`238,627 docs/s`）** | 与 Kùzu 共用 `active` 原子指针；`userData` 强绑 `generation + revision`；开关关闭一键回 Kùzu | **采用** |
| **B. 独立 Elasticsearch 集群** | 新增重型外部搜索集群进程，改写部署拓扑 | 30–50 GiB 盘 + 16–32 GiB 独立内存 | HTTP `_bulk` 约 2–5 小时 | 需额外维护双写、鉴权与水位对账 | 运维与内存成本过高，不采用 |
| **C. Tantivy Sidecar（Rust/Python）** | 新增跨语言 HTTP Sidecar 进程 | ~15–20 GiB 盘 + 低内存 | ~10–15 分钟 | 多一跳本地 HTTP 与跨语言进程运维 | 不如 Java 21 原生 Lucene 简洁，不采用 |

## 3. 核心设计决策

1. **目录与版本契约**：伴生索引置于 `<snapshot-root>/<uuid>/lucene/`，与同目录 `projection.kuzu` 共享 `active` 原子指针。离线构建命令 `KuzuSnapshotBuilder build-lucene` 先只读校验 `projection.kuzu` 的 `(generation, revision)` 与 Parquet 清单一致，写入临时目录 `lucene.tmp/`、校验 `numDocs == manifest.works()` 并写入 Lucene `liveCommitData(schema=v1, generation, revision, works, hasYears, hasFullText, hasScopes)` 后原子改名，**全程不修改已有 `244 GiB` `projection.kuzu`**。
2. **字段与分析器**：自定义轻量 `WorkAnalyzer`（`StandardTokenizer` + `LowerCaseFilter` + `PorterStemFilter`，不丢停用词），索引 `title`（BM25）、`kind`/`nature`/`topic`/`org`（精确 `FILTER`）及 `publication_year`（`IntPoint` BKD Tree 范围过滤），同时以 LZ4 压缩存储 `id`/`title`/`kind`/`nature`/`year`/`ft`，使全文检索完全不占用 Kùzu 信号量与缓冲池。
3. **Block-Max WAND 与 `searchAfter` 分页**：首页使用 `TopScoreDocCollectorManager(limit, null, limit)` 开启完整 `ScoreMode.TOP_SCORES` 动态剪枝；多词优先 `MUST`（AND），首页为空自动回退 `SHOULD`（OR）；`Cursor` 携带可选 `luceneDocId`（绑定 `snapshot + revision`），翻页走 `searchAfter` 零重复零漏项，兼容无 `luceneDocId` 旧游标。
4. **增量回放与撤权守门**：只读模式使用只读 `SearcherManager`；增量模式下由 `KuzuSnapshots.apply(KuzuDelta)` 在 Kùzu 提交后同步调用 `LuceneWorkIndex.applyDelta(batch)` 删除撤权/替换文档并刷新 NRT `SearcherManager`。若 Lucene 更新失败，即时将当前快照 `luceneUsable` 置 `false` 自动降级至 Kùzu FTS，确保撤权绝不延迟、绝不返回过期数据。
5. **零额外 Parquet 依赖**：离线 `build-lucene` 直接复用已有 `kuzu-0.11.3.jar` 的 `LOAD FROM '*.parquet'` 多线程流式读取 `works/part-*.parquet`，`query-service` 仅新增 `lucene-core:10.2.2` 与 `lucene-analysis-common:10.2.2` 两个零冗余传递依赖的 JAR。

## 4. 2026-12-06 1 亿实库验证证据

- **环境**：AICS 30574（16 vCPU，NFS 存储 `/workspace/volume/o/data_100m_kuzu`，JVM `-Xms512m -Xmx4g --add-modules jdk.incubator.vector`，Kùzu 缓冲池严格限制 `24 GiB`），数据口径 `REAL`（`100,397,695` 篇）。
- **离线建索引**：82 个 Parquet 分片（`19 GiB`），12 线程耗时 **`420.73s`**（`238,627 docs/s`），精确入库 `100,397,695` 条，落盘 **`16 GiB`**。
- **查询对比（无结果缓存，纯 1 亿篇现算）**：

| 查询项（1 亿真库，REAL） | 原 Kùzu<br>`32G / 1t` | 优化 Kùzu<br>`24G / 8t` 热 | **嵌入式 Lucene 10 冷** | **嵌入式 Lucene 10 热** | 相对原基线提速 |
| --- | --- | --- | --- | --- | --- |
| `"cancer"` | `27,990 ms` | `2,900 ms` | `484.12 ms` | **`4.14 ms`** | **6,760×** |
| `"quantum"` | `19,280 ms` | `1,136 ms` | `419.61 ms` | **`4.77 ms`** | **4,042×** |
| `"graph database"` | `36,220 ms` | `1,768 ms` | `631.21 ms` | **`12.46 ms`** | **2,907×** |
| `"transformer attention"` | — | `1,966 ms` | `573.29 ms` | **`15.94 ms`** | — |
| `"neural network"` | `52,110 ms` | `5,211 ms` | `772.21 ms` | **`17.70 ms`** | **2,944×** |
| `"machine learning"` | `45,220 ms` | `4,863 ms` | `590.24 ms` | **`21.51 ms`** | **2,102×** |
| `"machine learning"` + 年份 `2020–2025` | `41,490 ms` | `6,525 ms` | `791.36 ms` | **`50.49 ms`** | **822×** |
| `searchAfter` 第 2 页翻页 | — | — | `320.39 ms` | **`52.71 ms`** | — |

- **100 并发混合压测实测**（`100` 并发线程，80% 为 25 组多样化未缓存关键词与年份范围 `2018–2025` + 20% Kùzu 完整详情，无结果缓存）：
  - **冷突发轮（500 请求，含 19 组 NFS 首读）**：总耗时 **`3.34s`**（**`149.6 RPS`**）、错误 **`0 / 500`（`0.0000%`）**，检索 P50 `232.06 ms` / P95 `2,496.46 ms`，详情 P50 `116.18 ms`；
  - **稳态轮（1,000 请求，预热后无结果缓存）**：总耗时 **`1.78s`**（**`561.5 RPS`**）、错误 **`0 / 1,000`（`0.0000%`）**，**检索（800 条）`P50 = 113.14 ms` / `P95 = 316.11 ms`（稳过 `≤ 500 ms` 验收门槛）/ `P99 = 400.59 ms`**，详情（200 条）`P50 = 200.58 ms` / `P95 = 399.67 ms`；
  - **整进程峰值物理内存**：**`VmHWM = 13.37 GiB`**（`14,018,544 kB`，64 GiB 机剩余 `>50 GiB`）。
- **未执行项声明**：以上为 AICS `30574` NFS 离线直测结果；迁至华为云本地 SSD 并通过独立同区发压机经完整 HTTP/Nginx 链路（含 Core 公开屏障）复测 100–500 并发后，再补录端到端线上压测报告。

## 5. 风险与回滚

- **风险**：① 仅索引 `title`（不含 `abstract_text`），与现有 Kùzu `title` FTS 同口径，摘要语义检索继续由 238 万 HNSW 承载；② 线上启动建议附加 `--add-modules jdk.incubator.vector` 以启用 JDK 21 Panama AVX-512 向量化（不加也可正常运行，仅打印提示日志）。
- **回滚**：环境变量设置 `CN_KUZU_LUCENE_ENABLED=false` 重启 `query-service` 即可秒级回退至 Kùzu FTS；伴生 `lucene/` 目录可随时删除或离线重建，不影响 `projection.kuzu` 与 PostgreSQL 权威库。
