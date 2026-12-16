# Kùzu 公开投影对照运行

Query 可开启内部 BM25 对照入口。它要求通过服务令牌鉴权，与 Core 校验公开资格，并且只读取与 Query 已发布代号、修订完全一致的 Kùzu 快照。入口接受 `q`、`dataNature`（默认 `REAL`）和 `limit`（1–100），返回成果 ID、分数和发布版本。规则对照由 PostgreSQL 公开接口及本入口共同提供。

## 数据组论文包接收

数据组的 `manifest.json` 声明 schema 1.0.0、来源、数据性质、分表计数及分片 SHA-256。论文主表及关系表使用同一分片名，每组内以 `sourceCode + sourceRecordId` 关联，机构额外使用 `authorSlot` 关联署名。`totalContractRows` 排除拒绝表，`totalSizeBytes` 包含拒绝分片。

在运行机为 Python 安装 `pyarrow` 后，可先验证单组或全包。验证在独立临时 SQLite 中连接一组行，流式读取 Parquet，检查文件哈希、行数、Zstd 编码、主键与关联完整性。校验动作仅读取数据组目录。

```bash
python ops/local/import-paper-parquet.py /path/to/sample_10k_v1/manifest.json
python ops/local/import-paper-parquet.py /path/to/scale_v1/manifest.json --group oa_0000_s00
```

实际入库使用已有 Core 来源交接契约。事先在 Core 注册相应来源，核准字段白名单，并通过本地进程环境提供 Ingestion 服务令牌。传入 Core 地址、清单中各来源的配置版本和单独的检查点。成功交接后可用同一命令恢复，Core 处理稳定 ID、重复和冲突、公开资格以及 Outbox，Query 再按已发布水位导出 Kùzu 快照。

```bash
python ops/local/import-paper-parquet.py /path/to/sample_10k_v1/manifest.json \
  --core-url http://127.0.0.1:8081 --checkpoint /path/to/sample-intake.sqlite \
  --source OPENALEX=1 --source DBLP=1 --source CROSSREF=1
```

清单中的书目、署名、机构、主题、开放全文位置和来源引用计数映射至现有接收字段。引用明细与拒绝记录留在各自分片，引用拓扑的权威接收另走 Core 的引用观测接口。`validated` 是已映射来源行数，`accepted`、`attached`、`duplicate`、`rejected` 是 Core 的交接回执，公开有效数以 Query 水位事实为准。HTTP 批次目前用于受控导入和联调，亿级权威落库须另验吞吐与磁盘。

## 导出、构建和发布

1. 配置只读 `query_db` PostgreSQL 连接，可以使用 `PGSERVICE`、`PGSERVICEFILE` 和 `PGPASSFILE`。在 Python 环境安装 `psycopg[binary]` 和 `pyarrow`。
2. 执行 `python ops/local/export-kuzu-projection.py /path/to/exports`。导出器使用同一个只读 REPEATABLE READ 事务读取已发布版本和全部分片，打印完成目录。将大型导出安排在低峰，监测 PostgreSQL 长事务和 I/O。只有具备已登记来源字段许可的 Query 实例可作为导出源。
3. 包中的构建器支持下列命令。构建进程与 Query 进程可以分别配置缓冲区。构建成功后记录输出的 UUID。在独立实例校验迁移包时，按下表核对成果、学者和参与关系计数。

```bash
# 常规单进程建库（适用于百万级）
java -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  -cp query-service-0.2.0.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  build /path/to/snapshots /path/to/exports/export-id 256

# 亿级离线三阶段分 JVM 建库（防止跨阶段 C++ 内存碎片堆积）
# 阶段 A: 建图四表并核对行数 -> 输出 <snapshot-uuid>
java -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  -cp query-service-0.2.0.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  build-tables /path/to/snapshots /path/to/exports/export-id 143360 12

# 阶段 B: 仅 title FTS 倒排
java -Dkuzu.fts.columns=title -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  -cp query-service-0.2.0.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  build-fts /path/to/snapshots <snapshot-uuid> 163840 8

# 阶段 C: 238 万 HNSW 向量 + ProjectionMeta 定稿
java -Dkuzu.vector.cacheEmbeddings=true -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  -cp query-service-0.2.0.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  build-finalize /path/to/snapshots <snapshot-uuid> /path/to/exports/export-id 49152 12

# 伴生嵌入式 Apache Lucene 10 索引（ADR-007，不触碰已有 projection.kuzu，1 亿篇约 7 分钟 / 16 GiB）
java -Xms4g -Xmx12g -Dlucene.ramBufferMb=2048 -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  -cp query-service-0.2.0.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  build-lucene /path/to/snapshots <snapshot-uuid> /path/to/exports/export-id 12

# 独立验证（含 Kùzu FTS / HNSW / 伴生 Lucene 版本对账）并原子发布 active 指针
java -Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder \
  -cp query-service-0.2.0.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  publish /path/to/snapshots <snapshot-uuid> 256
```

| 分片目录 | Parquet 列序 |
| --- | --- |
| `works/part-*.parquet` | `id`、`title`、`abstract_text`、`kind`、`nature`、`topic_ids`、`organizations`、`publication_year` |
| `scholars/part-*.parquet` | `id` |
| `authorships/part-*.parquet` | `from` 学者 ID、`to` 论文 ID |

分片与 `manifest.properties` 同目录传输。清单含 `generation`、`revision`、`works`、`scholars`、`authorships`。构建器创建独立快照目录，核对三个计数后建立 BM25 索引并关闭写句柄。发布命令重新以只读模式打开库检查索引，然后在同一文件系统原子更新活动指针。跨 CPU 架构时传 Parquet，图库由目标节点重新构建。

领域和机构列为字符串列表，完整导出在清单中写入 `scope_columns=true` 和 `year_column=true`。旧分片仍可构建原有能力的快照，年份筛选需重新导出带年份的基线，合作网络需带范围列。构建器默认单线程与双列全文索引（`title,abstract_text`）；在大规模离线构建节点可传入线程数并通过 JVM 参数按需切换：
- `-Dkuzu.fts.columns=title`：仅对 `title` 建立 BM25 倒排（`abstract_text` 仍原样存储供详情展示与向量编码），1 亿全量建库内存由 `530–650 GB` 降至 `~190–205 GB`、稳态成品库由 `~316 GB` 降至 `~170–195 GB`（详见 ADR-006 实测数据）。
- `-Dkuzu.vector.cacheEmbeddings=true`：在 64–256 GiB 大内存建库机上构建百万级 HNSW 索引时开启嵌入缓存以显著加速（默认 `false` 保护低内存测试机）。
- 通用构建与抽样脚本见 `ops/local/build-kuzu-parquet-from-batch.py`、`ops/local/build-kuzu-from-parquet.sh`、`ops/local/export-top-cited-for-embedding.py` 与 `ops/local/encode-paper-embeddings-mlu.py`。

## 启用、查询调优与二级回退

将 `CN_KUZU_SNAPSHOT_ROOT` 指向绝对路径，设置 `CN_KUZU_ENABLED=true`。服务读进程只需目录读取权限。调用 `GET /internal/v1/maintenance/kuzu/search?q=graph` 时使用现有 Core 服务身份。快照未就绪或水位不符时返回 503。旧句柄由最后一个读取者释放，运维确认无人使用后再回收快照目录。

**亿级只读查询推荐调优参数（见 ADR-006 / ADR-007）**：
- `CN_KUZU_LUCENE_ENABLED=true`：开启伴生嵌入式 Lucene 10 索引（需快照目录含同版本 `lucene/`；若缺失或版本不匹配自动安全降级至 Kùzu FTS）；启动 JVM 推荐附带 `--add-modules jdk.incubator.vector` 以启用 Panama AVX-512 向量化。
- `CN_KUZU_BUFFER_MIB`：64 GiB 主机推荐 `24576`（24 GiB，配合 `-Xmx4g` 为 OS 与其他服务留足冗余）；128 GiB 主机推荐 `65536–81920`。
- `CN_KUZU_QUERY_THREADS=0`（默认自动取 `min(8, CPU)`）、`CN_KUZU_MAX_CONCURRENT_SEARCHES=2`（重查询槽；快车道详情与向量元数据独立使用 32+ 信号量不被阻塞）、`CN_KUZU_SEARCH_ACQUIRE_TIMEOUT_MS=5000`、`CN_KUZU_QUERY_TIMEOUT_MS=15000`（1 亿库 Kùzu 回退时防热门泛词误超时）。

**二级一键回退**：
1. 停用 Lucene、退回 Kùzu FTS：设置 `CN_KUZU_LUCENE_ENABLED=false` 重启即可；
2. 停用 Kùzu、退回 PostgreSQL：先将 `CN_QUERY_GRAPH_QUERY_MODE` 切回 `POSTGRES_ONLY`，再停用 `CN_KUZU_ENABLED=false`。

正式数据盘按单代 Kùzu + Lucene 规划（1 亿真库合计 `261 GiB`）。首次用空目录构建并核对水位。重建时可在另一目录所在的独立盘或独立节点构建，或安排维护窗口释放当前快照后再构建。维护窗口使用 PostgreSQL 回退，已核验的 Parquet 和权威库保留可重建能力。

## 增量与合作网络

- 在 Query 启用 `CN_KUZU_INCREMENTAL_ENABLED=true`，让发布事务从该时点开始记录修订。再导出已发布基线，以覆盖记录开始前的数据。活动目录只由一个 Query 进程以读写模式打开。
- PostgreSQL 提交后，Kùzu 在单个本地事务重放受影响成果并更新全文索引、水位。若存在修订缺口、异常范围或超出预算，使用 PostgreSQL 生成并发布新基线。关闭增量开关可重新以只读方式打开快照。
- 使用 `CN_QUERY_GRAPH_QUERY_MODE=KUZU_SHADOW_COMPARE` 对照公开合作网络。比对同一修订的筛选、强度、路径及每跳共同论文。验收使用 `KUZU_STRICT`，受控切换使用 `KUZU_WITH_PG_FALLBACK`，回退使用 `POSTGRES_ONLY`。
- Compose 将 `kuzu-data` 挂载到 Query 的 `/app/kuzu`。快照构建和复制应能让 Query 容器 UID 1001 读取，增量模式还需对活动快照具备写权限。

## 公开水位校验

- PostgreSQL 从同一行、同一语句读取目录修订和要求的公开修订。Core 默认每次都读 PostgreSQL，适用于多 Core 共库或其他进程会写入水位的环境。
- 仅在确认所有水位写入都由同一个 Core 进程的 Outbox 事务完成时，可设置 `CN_PUBLIC_BARRIER_SINGLE_WRITER=true`。稳态命中内存快照，无需查库。写事务在修改水位前清除快照，事务完成后首次读取从 PostgreSQL 重新填充。导入、恢复或滚动期间可能出现额外写进程，应保持该开关关闭。
- Query 默认只合并尚未发出的水位读取。批次发出后到达的请求加入下一批，各请求仍单独比对自己的投影版本。权威不可确认、投影落后或等待超时时，公开查询按现有规则返回 503。`CN_PUBLIC_BARRIER_BATCHING_ENABLED=false` 可恢复逐请求校验。
- Query 复用现有 HTTP 客户端及其长连接。Core 和 Query 的 JDBC 池可通过各自的 `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` 与 `SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE` 调整，默认值沿用原配置。

## 带游标的 BM25 检索

启用 `CN_KUZU_PUBLIC_SEARCH_ENABLED=true` 后，公开客户端可调用 `GET /api/v1/public/search/indexed-achievements`。请求必填 `q`，可选 `dataNature`、`type`、`topic`、`organization`、`yearFrom`、`yearTo`、`limit` 和 `cursor`。年份含端点，指定范围时排除未知年份。使用第一页的 `nextCursor` 时保持其余参数一致。游标绑定活动快照、发布修订和筛选条件，变化时返回 409；源公开资格水位未达到时返回 503。每条结果含成果 ID、题名、类型、数据性质和分数。分数相同时按成果 ID 排序。

结果在通过权威水位校验后才读取进程内有界缓存。启用 `CN_KUZU_CACHE_REDIS_ENABLED=true` 可写入 Query 的 Redis 缓存实例，缓存键绑定来源快照、修订、筛选条件和游标。Redis 发生错误时使用 Kùzu 原生检索，Redis 有独立的并发上限和短暂退避。原有成果检索入口继续提供原排序、年份与导出契约。

## 按 ID 查询和 Redis Bloom

`GET /api/v1/public/search/indexed-achievements/{id}` 在同一公开屏障后读取索引成果，接受 `dataNature`。启用 `CN_KUZU_ID_BLOOM_ENABLED=true` 后，Query 可用 Redis 6380 上同快照同修订的位图排除不存在的 ID。Bloom 命中后仍核实 Kùzu，位图不存在、格式无效或 Redis 暂不可用时回源。增量推进后优先回源，直到发布对应版本的位图。

从生成该快照的**同一份**完整导出构建位图，用构建命令返回的 UUID，发布时将整个文件单次 `SET`。用仅具该键前缀写权的本地发布身份，Redis 凭据通过本地环境提供。运维在确认该快照不再活动后回收其位图键。

```bash
key=$(python ops/local/build-kuzu-id-bloom.py /path/to/export SNAPSHOT_UUID /path/to/work-ids.bloom)
redis-cli -h 127.0.0.1 -p 6380 -x SET "$key" < /path/to/work-ids.bloom
```

位图按每条成果 10 bit 分配，1 亿条约 125 MB，Redis 内存预算还须覆盖缓存、蓝绿并存和构建传输。

## HNSW 向量对照

首批只构建 BM25 和关系图。后续可在导出时加 `--vector-candidates 1000000 --citation-source OPENALEX`，以单一计数来源的引用数降序、成果 ID 升序选取真实公开生效论文。候选输出到 `vector-candidates/`，数量上限 200 万，随同一导出的代号与修订交给向量任务。候选文件只有题名、摘要和 ID，构建器仍可直接忽略该目录。

离线数据任务可在已导出的目录中增加 `embeddings/part-*.parquet`，列序为 `id`、`embedding`。`id` 对应同一份 `works/` 中的公开论文，`embedding` 是固定维度的 Float32 列表。向量应来自同一版本模型，坐标须为有限数值，使用余弦距离时向量须为非零。清单同时增加 `embedding_model`、`embedding_dimension`、`embeddings`，最后一个字段记录向量行数。构建端校验论文归属、行数和索引，在线服务按快照版本读取。

持有 Core 服务身份的调用方可向 `POST /internal/v1/maintenance/kuzu/similar` 提交 `model`、`embedding` 和可选 `limit`、`dataNature`。结果按余弦距离升序返回。数据性质筛选在有界候选集中执行，筛选较严时结果可少于 `limit`。当前向量索引随无成果变更的连续修订一起推进。增量涉及成果变更时，旧 HNSW 返回 503，直到含对应向量的下一代快照发布。BM25 与合作网按各自水位提供服务。

向量列的原始字节量按 `记录数 × 维度 × 4` 估算。1 亿条 384 维 Float32 向量约 153.6 GB，另需为图边、全文索引、源分片及蓝绿目录分配空间。正式配置依据实际向量覆盖率、模型维度与目标盘验证。

## 开放全文

论文详情向已登录用户显示符合授权的开放全文入口。Core 在跳转时复核论文当前公开状态、来源展示授权、来源字段白名单和链接许可，再以 302 跳转到外部 HTTPS 站点。

来源 `payload` 提供 `fullTextUrl`、`fullTextLicense` 与 JSON 布尔字段 `fullTextOpenAccess`。逐个来源确认这三个字段的采集和展示许可后登记白名单。设置 `CN_FULL_TEXT_ALLOWED_HOSTS` 与 `CN_FULL_TEXT_ALLOWED_LICENSES` 的逗号分隔列表，配置为空时跳转不可用。基于 `sample_10k_v1` 实测的常见开放全文主机与许可参考：

- 推荐开放许可起始白名单：`cc-by,cc-by-sa,cc-by-nc,cc-by-nc-sa,cc-by-nd,cc-by-nc-nd,public-domain`
- 推荐开放仓储/出版商主机参考：`pmc.ncbi.nlm.nih.gov,arxiv.org,www.mdpi.com,journals.plos.org,www.frontiersin.org,www.nature.com,link.springer.com,onlinelibrary.wiley.com,iopscience.iop.org,academic.oup.com`

## 引用 Top-K、原生 SHORTEST、分面统计与增量向量

- **多跳引用 Top-K**：导出时传入 `--core-dsn` 可生成 `citations/part-*.parquet` 并在 Kùzu 构建 `Cites` 边表；公开入口 `GET /api/v1/public/search/indexed-achievements/{id}/citations?direction=BOTH&hops=2&topK=10&dataNature=REAL` 与内部入口 `GET /internal/v1/maintenance/kuzu/citations/{id}` 严格受公开屏障与跳数/Top-K 预算保护。
- **原生 SHORTEST 合作路径**：设置 `CN_KUZU_NATIVE_SHORTEST_ENABLED=true` 可优先用 Kùzu `ALL SHORTEST 1..12` 计算合作最短路径并校验逐跳公开证据，超限或复杂过滤时自动回退到有界双向 BFS，保证并列路径字典序与证据语义一致。
- **Kùzu 公开分面与概览**：`GET /api/v1/public/search/indexed-facets` 与 `GET /api/v1/public/search/indexed-overview` 直接从当前同水位快照聚合类型、主题、机构、年份及站内引用计数。
- **开放全文 URL 前缀压缩**：`KuzuUrlCodec` 对常见开放全文 URL 公共前缀做可逆紧凑编码（`@<id>:<suffix>`），导出包含 `full_text_column=true` 时在按 ID 读取时自动还原。
- **增量向量刷新**：在增量模式下，持有 Core 服务身份的调用方可向 `POST /internal/v1/maintenance/kuzu/vectors/incremental` 提交待删/待写高引论文向量，完成 `WorkEmbedding` 更新并推进向量水位；常规无向量变更回放仍维持 503 `VIEW_UPDATING` 撤权守门。

## 本地监控

在仓库根目录运行 `docker compose -f compose.yaml -f ops/compose/compose.observability.yaml up -d` 可开启监控覆盖配置。将 `CN_GRAFANA_ADMIN_PASSWORD` 放入本地环境配置，需要避开占用端口时设置 `CN_PROMETHEUS_PORT`、`CN_ALERTMANAGER_PORT` 和 `CN_GRAFANA_PORT`。监控容器从内部网络抓取 Query 指标，界面绑定回环地址。

Dashboard 展示 BM25 的 P50、P95、P99，Inbox 发布滞后、事件隔离、Kùzu 回放滞后及内部鉴权拒绝。Alertmanager 默认在本机提供告警状态，外发渠道待明确接收人和独立凭据后配置。

## 隔离烟测

本地构建通过后，使用打包产物、Python 导出器和独立 PostgreSQL 16 二进制执行：

```bash
python ops/verify/kuzu-isolated-smoke.py \
  services/query-service/target/query-service-0.2.0.jar \
  ops/local/export-kuzu-projection.py /path/to/scratch \
  --pg-bin /path/to/postgresql/bin
```

该命令在临时目录启动只监听回环地址的数据库、Query 和 Core 水位桩，验证真实 Flyway、投影导出、BM25 游标、HNSW 构建、合作路径证据、REAL／ALL 作用域、内部路由鉴权、撤权拒绝、事件隔离和 Prometheus 指标。输入使用合成论文和向量，脚本退出时停止测试进程。

CI 还使用独立 Redis 和打包后的 Core 运行接口及重建回归。安装 `pyarrow`、`psycopg[binary]` 和 `redis>=5,<7` 后，可用一次性服务本地复跑：

```bash
python tests/api/smoke-kuzu-search.py \
  services/query-service/target/query-service-0.2.0.jar \
  ops/local/export-kuzu-projection.py /path/to/scratch \
  --pg-bin /path/to/postgresql/bin --redis-service-port 16379 \
  --core-jar services/core-service/target/core-service-0.2.0.jar
```

传入 `--pg-service-port` 时，使用回环地址的空 `cn_kuzu_smoke` 数据库、可创建测试数据库的 `cn_smoke` 账号及环境变量 `CN_KUZU_SMOKE_PG_PASSWORD`。脚本还会创建独立的 `cn_kuzu_core_smoke`，写入合成论文和临时登录会话。同一批样本覆盖 Kùzu 与 PostgreSQL 的公开筛选和路径证据、图查询降级、Redis Bloom、游标冲突、水位滞后和授权全文跳转。

Query 维护入口 `POST /internal/v1/maintenance/rebuild` 在 Core 导出修订跳变时按 200 ms、400 ms 退避，单次请求最多尝试三轮。每轮重新读取目录修订并创建独立的投影代。返回的 `attempts` 是本次请求的实际尝试次数，运行记录可通过 `GET /internal/v1/maintenance/generations` 查询。持续跳变时最后一轮返回 `ABORTED`，失败代仍由既有清理入口回收。

## QQ SMTP 本地检查

在本地忽略的 `.env` 填写发送账号 `SMTP_USERNAME` 与授权码，并启用 `SMTP_ENABLED=true` 后，执行 `python ops/local/check-qq-smtp.py`。检查只做 QQ 的 TLS 连接和认证。账号已通过 `V24` 支持已验证邮箱绑定与事务后异步 `email_outbox` 投递；并发压测期保持 `SMTP_ENABLED=false` 防止外部邮箱频控。

## 华为云 32 GiB 在线只读覆盖配置

1 亿全量快照在 256 GiB `x86_64` 离线节点预构建完成后，可在华为云 32 GiB 主机叠加 `ops/compose/compose.huawei-32g.yaml` 启动在线服务（Kùzu 缓冲池 14 GiB、Redis 缓存 3.5 GiB、PG 2.5 GiB、Query 容器总限额 16 GiB）：

```bash
docker compose -f compose.yaml -f ops/compose/compose.observability.yaml \
  -f ops/compose/compose.huawei-32g.yaml up -d
```
