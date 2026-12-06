-- =============================================================================
-- CognitaNexus query-service 迁移 V9：站内引用边读投影与 Kùzu 增量变更捕获（AD #4）
-- =============================================================================

CREATE TABLE qry_citation_edge (
    generation            text NOT NULL,
    citing_achievement_id text NOT NULL,
    cited_achievement_id  text NOT NULL,
    PRIMARY KEY (generation, citing_achievement_id, cited_achievement_id),
    CONSTRAINT ck_qry_citation_no_self CHECK (citing_achievement_id <> cited_achievement_id)
);

CREATE INDEX ix_qry_citation_edge_cited
    ON qry_citation_edge (generation, cited_achievement_id);

COMMENT ON TABLE qry_citation_edge IS
    '站内解析后的有向引用边（citing -> cited），供 Kùzu 增量重放同步 Cites 边。';

CREATE FUNCTION qry_capture_kuzu_citation_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    journal_revision bigint := nullif(current_setting('cn.kuzu_capture_revision', true), '')::bigint;
    journal_generation text := current_setting('cn.kuzu_capture_generation', true);
BEGIN
    IF journal_revision IS NULL THEN
        RETURN NULL;
    END IF;
    IF TG_OP <> 'INSERT' THEN
        IF OLD.generation <> journal_generation THEN
            RAISE EXCEPTION 'Kuzu citation journal generation does not match the changed row';
        END IF;
        INSERT INTO qry_kuzu_change (generation, revision, work_id)
        VALUES (OLD.generation, journal_revision, OLD.citing_achievement_id)
        ON CONFLICT DO NOTHING;
        INSERT INTO qry_kuzu_change (generation, revision, work_id)
        VALUES (OLD.generation, journal_revision, OLD.cited_achievement_id)
        ON CONFLICT DO NOTHING;
    END IF;
    IF TG_OP <> 'DELETE' THEN
        IF NEW.generation <> journal_generation THEN
            RAISE EXCEPTION 'Kuzu citation journal generation does not match the changed row';
        END IF;
        INSERT INTO qry_kuzu_change (generation, revision, work_id)
        VALUES (NEW.generation, journal_revision, NEW.citing_achievement_id)
        ON CONFLICT DO NOTHING;
        INSERT INTO qry_kuzu_change (generation, revision, work_id)
        VALUES (NEW.generation, journal_revision, NEW.cited_achievement_id)
        ON CONFLICT DO NOTHING;
    END IF;
    RETURN NULL;
END $$;

CREATE TRIGGER qry_kuzu_citation_change
    AFTER INSERT OR UPDATE OR DELETE ON qry_citation_edge
    FOR EACH ROW EXECUTE FUNCTION qry_capture_kuzu_citation_change();

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'query_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE qry_citation_edge TO query_app;
    END IF;
END $$;
