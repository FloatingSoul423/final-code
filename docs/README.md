# 工程文档总目录

> 信息优先级遵守仓库根目录 [AGENTS.md](../AGENTS.md) §0：课程定稿原件（`docs/course/`，2026-11-11）保持只读；工程实施与架构演进以当前 ADR、代码与经时间标注的实测记录为准。

## 规范与协作

- [仓库协作与工程规范（AGENTS.md）](../AGENTS.md)
- [分支与 PR 规范](BRANCHING.md)
- [编码规范](standards/编码规范.md)
- [并行协作与模块归属](PARALLEL_COLLABORATION_SPEC.md)
- [团队分工与阶段目标](TEAM_DIVISION_AND_PHASES.md)
- [技术方案与验收待办（TECH_PLAN_AND_TODO）](TECH_PLAN_AND_TODO.md)
- [来源许可与字段白名单](engineering/来源许可与字段白名单说明.md)

## 架构决策记录（ADR）

- [ADR-005：Neo4j 图投影（对照与回退路线）](architecture/ADR-005-neo4j-graph-projection.md)
- [ADR-006：以 Kùzu 承载可重建公开读投影（1 亿真库实测与优化）](architecture/ADR-006-kuzu-read-projection.md)
- [ADR-007：以嵌入式 Apache Lucene 10 加速亿级全文检索](architecture/ADR-007-embedded-lucene-search-index.md)
- 课程阶段 ADR-001 ~ ADR-004 位于 [`docs/course/architecture/adr/`](course/architecture/adr/)（历史定稿，只读）

## 运维、部署与压测

- [ADR-008：从 Kùzu 迁移到嵌入式 LadybugDB](architecture/ADR-008-ladybugdb-read-projection.md)
- [LadybugDB + Lucene 公开读投影构建、发布、调优与回退手册](ops/kuzu-read-projection.md)
- [1 亿真实论文查询与高并发性能评测报告（10 VU 至 10,000 VU）](ops/kuzu-100m-benchmark-report.md)
- [华为云部署与迁移准备（当前 1 亿实库单机方案 & 历史 Neo4j 方案）](ops/huaweicloud-migration-prep.md)
- [对象存储（OBS / OCI S3）认领材料与异地备份说明](ops/oracle-object-storage.md)
- [一阶段本地环境核查报告](ops/phase1-environment-report.md)
- [容器化部署拓扑说明（ops/compose）](../ops/compose/README.md)
- [本地开发与排错启动检查（RESTART）](../RESTART.md)
- [容量与并发性能压测手册（tests/perf）](../tests/perf/README.md)

## 课程定稿资料（只读）

- [课程定稿目录说明](course/README.md) · [课程定稿索引](course/课程定稿索引.md)
- [GitHub `course-docs` 归档分支](https://github.com/CognitaNexus/CognitaNexus/blob/course-docs/docs/README.md)
