// ============================================================================
// CognitaNexus 核心权威图库 (neo4j-core :7687, Neo4j 5 Community 独立实例)
// 归属服务：Core (:8081) 独占读写
// ============================================================================

CREATE CONSTRAINT uq_scholar_id IF NOT EXISTS FOR (n:Scholar) REQUIRE n.id IS UNIQUE;
CREATE CONSTRAINT uq_institution_id IF NOT EXISTS FOR (n:Institution) REQUIRE n.id IS UNIQUE;
CREATE CONSTRAINT uq_work_id IF NOT EXISTS FOR (n:Work) REQUIRE n.id IS UNIQUE;
CREATE CONSTRAINT uq_field_id IF NOT EXISTS FOR (n:Field) REQUIRE n.id IS UNIQUE;
CREATE CONSTRAINT uq_field_name IF NOT EXISTS FOR (n:Field) REQUIRE n.name IS UNIQUE;
CREATE CONSTRAINT uq_claim_id IF NOT EXISTS FOR (n:Claim) REQUIRE n.id IS UNIQUE;
CREATE CONSTRAINT uq_audit_log_id IF NOT EXISTS FOR (n:AuditLog) REQUIRE n.id IS UNIQUE;
CREATE CONSTRAINT uq_user_id IF NOT EXISTS FOR (n:UserAccount) REQUIRE n.id IS UNIQUE;
CREATE CONSTRAINT uq_user_email IF NOT EXISTS FOR (n:UserAccount) REQUIRE n.email IS UNIQUE;
CREATE CONSTRAINT uq_profile_slug IF NOT EXISTS FOR (n:UserProfile) REQUIRE n.slug IS UNIQUE;
CREATE CONSTRAINT uq_auth_id IF NOT EXISTS FOR (n:PortalAuthorization) REQUIRE n.id IS UNIQUE;
CREATE CONSTRAINT uq_source_id IF NOT EXISTS FOR (n:ApprovedSource) REQUIRE n.id IS UNIQUE;
CREATE CONSTRAINT uq_source_record_key IF NOT EXISTS FOR (n:SourceRecord) REQUIRE (n.sourceId, n.externalId, n.contentHash) IS UNIQUE;
CREATE CONSTRAINT uq_patent_no IF NOT EXISTS FOR (n:Patent) REQUIRE (n.system, n.patentNo) IS UNIQUE;
CREATE CONSTRAINT uq_project_no IF NOT EXISTS FOR (n:ResearchProject) REQUIRE (n.numberSystem, n.projectNo) IS UNIQUE;
CREATE CONSTRAINT uq_changelog_ver IF NOT EXISTS FOR (n:ChangeLog) REQUIRE n.revision IS UNIQUE;
CREATE CONSTRAINT uq_idem_key IF NOT EXISTS FOR (n:IdempotencyRecord) REQUIRE (n.actorKey, n.operation, n.key) IS UNIQUE;

CREATE INDEX idx_work_type_status IF NOT EXISTS FOR (w:Work) ON (w.type, w.visibility, w.dataKind);
CREATE INDEX idx_work_year IF NOT EXISTS FOR (w:Work) ON (w.year);
CREATE INDEX idx_work_updated IF NOT EXISTS FOR (w:Work) ON (w.updatedAt);
CREATE INDEX idx_scholar_status IF NOT EXISTS FOR (s:Scholar) ON (s.visibility, s.claimStatus);
CREATE INDEX idx_claim_status IF NOT EXISTS FOR (c:Claim) ON (c.status, c.createdAt);
CREATE INDEX idx_auth_active_user IF NOT EXISTS FOR (a:PortalAuthorization) ON (a.userId, a.status);
CREATE INDEX idx_auth_active_scholar IF NOT EXISTS FOR (a:PortalAuthorization) ON (a.scholarId, a.status);
CREATE INDEX idx_audit_time IF NOT EXISTS FOR (l:AuditLog) ON (l.createdAt);
CREATE INDEX idx_participated_status IF NOT EXISTS FOR ()-[r:PARTICIPATED_IN]-() ON (r.status);
