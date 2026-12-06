// ============================================================================
// CognitaNexus 采集暂存图库 (neo4j-ingestion :7688, Neo4j 5 Community 独立实例)
// 归属服务：Ingestion (:8082) 独占读写
// 说明：跨库交接不采用分布式事务，通过 StagingBatch.handoffStatus 与 Core 幂等键补偿保证一致
// ============================================================================

CREATE CONSTRAINT uq_task_id IF NOT EXISTS FOR (t:CollectionTask) REQUIRE t.id IS UNIQUE;
CREATE CONSTRAINT uq_staging_batch_id IF NOT EXISTS FOR (b:StagingBatch) REQUIRE b.batchId IS UNIQUE;
CREATE CONSTRAINT uq_raw_record_key IF NOT EXISTS FOR (r:RawSourceRecord) REQUIRE (r.sourceId, r.externalId, r.contentHash) IS UNIQUE;

CREATE INDEX idx_task_status_source IF NOT EXISTS FOR (t:CollectionTask) ON (t.status, t.sourceId);
CREATE INDEX idx_task_lease IF NOT EXISTS FOR (t:CollectionTask) ON (t.leaseUntil);
CREATE INDEX idx_batch_handoff IF NOT EXISTS FOR (b:StagingBatch) ON (b.handoffStatus, b.createdAt);
