# tests/perf —— 容量与并发测试资产

第三批（容量与恢复）新增。目的不是「跑一次好看的数」，而是让每次都留下可比对的数据量、环境、查询集与原始结果。

| 文件 | 作用 |
| --- | --- |
| `seed-core.sql` | 往 core 造合成规范实体（固定种子）。`psql -v n=1000000 -v seed=0.42 -1 -f` |
| `seed-query.sql` | 往 query 投影造同一批成果、参与关系、领域、机构、合作边（同一 id、同一分布） |
| `counts.core.sql` / `counts.query.sql` | 分层计数与表体积：把「100 万条」拆成实体数、类型、公开资格、数据性质、关系与边 |
| `explain.sql` | 与检索／统计／网络实际发出的 SQL 形状一致的固定查询集，含 `EXPLAIN ANALYZE` |
| `load.mjs` | 活跃用户混合负载生成器（50/20/15/10/5 场景比例、声明思考时间、分位统计） |
| `load-kuzu.js` | k6 混合读负载，覆盖 BM25、按 ID 查询、合作路径与预期 404 |

编排脚本在 `ops/perf/`：`stage-b.sh`（独立部署 + 建库 + 造数 + 计数 + 计划）、`restore-drill.sh`（备份恢复演练）。

## 几个不能省的口径

1. **合成数据全部 `SIMULATED`**。默认 `dataNature=REAL` 时一条都查不到，这是数据性质隔离在生效。容量探索必须显式 `dataNature=ALL`，报告里也要写明是演示口径。
2. **`n` 是「可检索去重成果数」**，不是原始行数。原始来源记录、来源归属、稳定标识注册表**没有造**——批量造假来源会制造伪多源，宁可留空并写明。
3. **活跃用户 ≠ RPS**。一个 VU 在思考时间之外循环执行一次任务；脚本输出里的 RPS 是稳定段平均值。
4. **P95 要在同一负载阶段内比较**。负载升高时 P95 可能下降，那是连接获取超时导致的快速失败，不是变快。
5. **造数要检查标题不是同一条**。曾因标量子查询只求值一次，10 万行标题完全相同，检索退化成全命中／零命中，`EXPLAIN` 看起来像索引问题。

## 跑之前

- 独立实例：`bash ops/local/test-db.sh start`（端口 55432）。
- 服务需要 Redis：`bash ops/local/start-infra.sh`（沙箱下必须以后台任务承载，否则进程组被回收）。
- `ops/perf/stage-b.sh up` 是前台阻塞的，调用方要用后台任务承载。

## Kùzu 混合负载

在独立发压机安装 k6，并准备固定 JSON 查询集。各条目的 `dataNature` 必填，按真实数据或合成数据选择作用域。按 ID 的缺失样本可给 `expectedStatus: 404`。

```json
[
  { "kind": "search", "q": "example keyword", "dataNature": "SIMULATED" },
  { "kind": "work", "id": "sample-work", "dataNature": "SIMULATED" },
  { "kind": "path", "from": "sample-author-a", "to": "sample-author-b", "dataNature": "SIMULATED" }
]
```

设置隔离环境地址和查询集后启动。经 Nginx 时在地址加 `/query`。`CN_TEST_P95_MS` 指定本轮测试门槛，默认 500 ms。验收记录应附本轮 VU 数、实际 RPS、失败率、数据性质、查询集、预热时间和运行规格。

```bash
CN_TEST_QUERY_URL=http://127.0.0.1:8083 \
CN_TEST_CASES=/path/to/cases.json CN_TEST_VUS=100 \
CN_TEST_RAMP=30s CN_TEST_DURATION=2m k6 run tests/perf/load-kuzu.js
```

也可给 `ops/verify/kuzu-isolated-smoke.py` 传入 `--k6-bin`，随隔离合成样本验证 2 VU 混合请求。

## 亿级快照离线直测（`KuzuSnapshotBuilder bench` / `bench-lucene` / `bench-scale`）

在离线高配机或目标云机挂载 1 亿实库快照目录后，可用 `query-service` 打包产物直接运行冷/热双轮、100 并发混合压测与千级/万级虚拟线程分层压测（严格限制 JVM 堆与 Kùzu 缓冲池，如 64 GiB 主机按 `-Xmx4g` + `24576 MiB` 为 OS 与其他服务保留充足冗余）：

```bash
# Kùzu 全链路（BM25 / 详情 / 1-2 跳引用 / 最短路径 / HNSW / 概览 / 10 并发隔离）
java -Xms512m -Xmx4g -cp query-service-0.2.0.jar \
  -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  bench /path/to/data_100m_kuzu 24576 8

# 伴生嵌入式 Lucene 10 冷/热基准 + 100 并发混合压测（25 组多样化未缓存查询 + 详情点查）
java -Xms512m -Xmx4g --add-modules jdk.incubator.vector -cp query-service-0.2.0.jar \
  -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  bench-lucene /path/to/data_100m_kuzu 24576 8

# 1,000 VU 与 10,000 VU 虚拟线程分层压测（原始 0% 缓存极限 / 真实 Zipf+L1+Singleflight / 冷缓存洪峰，同步输出 E2E 与 SVC）
java -Xms512m -Xmx4g --add-modules jdk.incubator.vector -cp query-service-0.2.0.jar \
  -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  bench-scale /path/to/data_100m_kuzu 24576 8
```

完整 1 亿实库 10 VU 至 10,000 VU 实测记录见 [1 亿真实论文查询与高并发性能评测报告](../../docs/ops/kuzu-100m-benchmark-report.md)。所有报告必须按 [AGENTS.md](../../AGENTS.md) §3.1 分别标明：硬件规格、存储介质（NFS / ESSD / 本地 NVMe）、数据性质（`REAL` / `SIMULATED` / `MIXED`）、缓冲池与堆上限、实测进程 `VmHWM` 峰值内存、冷热轮次、并发数、缓存穿透口径及 P50/P95/P99/错误率。
