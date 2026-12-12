# ADR-008 使用 LadybugDB 承载嵌入式公开读投影

## 背景

Kùzu 上游仓库已归档。ADR-006 的嵌入式图投影与 ADR-007 的 Lucene 伴生索引已在真实数据上验证。依照 `AGENTS.md` §1、§3.1、§4 和技术计划的规模验收要求，替换图引擎，同时保留现有查询端点、公开资格判定和可回滚发布。

## 决策

- Query 使用 Maven Central 的 `com.ladybugdb:lbug:0.23.0`。图查询、原生 BM25、HNSW、修订回放及离线 Parquet 扫描继续在 Query 进程内运行。保留既有 `CN_KUZU_*` 开关、脚本入口、内部路由、日志指标名与 journal 表名。
- FTS 和 VECTOR 按引擎版本和目标架构预装。镜像构建和 CI 检查下载哈希，Query 打开数据库时加载扩展。离线节点通过 `CN_LADYBUG_EXTENSION_DIR` 指定预装目录。
- 复用经对账的 Parquet 与原 `(generation, revision)`，在独立根下构建 `<uuid>/projection.lbug`，依据同一清单重建 `lucene/`。发布前须通过关系数量、向量归属与数量、全文与向量索引、Lucene 文档数与修订校验，再写本根下的原子 `active` 指针。服务端继续按 Core 公开屏障检查资格和修订。
- 以同一份输入重建可重复验证实体数和关系数，保留旧图文件。直接挂载旧二进制库依赖未建立的文件格式兼容保证。全量逻辑库导出再导入需额外持盘，当前已有完整 Parquet，直接用分片重建。

## 影响与回滚

迁移需要同时容纳旧库、新库及构建临时状态。Kùzu 1 亿评测保留为历史基线，LadybugDB 的磁盘、RSS、延迟和并发另行测量。PostgreSQL 仍为事实权威，课程定稿和 Flyway 迁移沿用原版。

切换时将新应用和新快照根作为同一发布单元。关闭 `CN_KUZU_LUCENE_ENABLED` 可回退至 LadybugDB FTS。需要退回旧引擎时，用上一个 Kùzu 应用版本配对旧快照根，并核对 Core 的公开水位。需要立即退出嵌入式图库时，将图查询模式切回 `POSTGRES_ONLY`，再停用 `CN_KUZU_ENABLED`。

构建与核验命令见[读投影运维手册](../ops/kuzu-read-projection.md)。官方资料见 [Java 构件](https://central.sonatype.com/artifact/com.ladybugdb/lbug/0.23.0)、[0.23.0 发布](https://github.com/LadybugDB/ladybug/releases/tag/v0.23.0)和[扩展管理](https://docs.ladybugdb.com/extensions/)。
