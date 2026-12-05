-- 仅记录已发布修订及受影响成果 ID。与 Query PG 投影在同一事务提交。
CREATE TABLE qry_kuzu_revision (
    generation text NOT NULL REFERENCES qry_generation (generation) ON DELETE CASCADE,
    revision bigint NOT NULL CHECK (revision > 0),
    PRIMARY KEY (generation, revision)
);

CREATE TABLE qry_kuzu_change (
    generation text NOT NULL,
    revision bigint NOT NULL,
    work_id text NOT NULL,
    PRIMARY KEY (generation, revision, work_id),
    FOREIGN KEY (generation, revision)
        REFERENCES qry_kuzu_revision (generation, revision)
        ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED
);

CREATE FUNCTION qry_capture_kuzu_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    journal_revision bigint := nullif(current_setting('cn.kuzu_capture_revision', true), '')::bigint;
    journal_generation text := current_setting('cn.kuzu_capture_generation', true);
BEGIN
    IF journal_revision IS NULL THEN
        RETURN NULL;
    END IF;
    IF TG_OP <> 'INSERT' THEN
        IF OLD.generation <> journal_generation THEN
            RAISE EXCEPTION 'Kuzu journal generation does not match the changed row';
        END IF;
        INSERT INTO qry_kuzu_change (generation, revision, work_id)
        VALUES (OLD.generation, journal_revision, OLD.achievement_id) ON CONFLICT DO NOTHING;
    END IF;
    IF TG_OP <> 'DELETE' THEN
        IF NEW.generation <> journal_generation THEN
            RAISE EXCEPTION 'Kuzu journal generation does not match the changed row';
        END IF;
        IF TG_OP = 'INSERT' OR NEW.achievement_id IS DISTINCT FROM OLD.achievement_id THEN
            INSERT INTO qry_kuzu_change (generation, revision, work_id)
            VALUES (NEW.generation, journal_revision, NEW.achievement_id) ON CONFLICT DO NOTHING;
        END IF;
    END IF;
    RETURN NULL;
END $$;

CREATE TRIGGER qry_kuzu_achievement_change
    AFTER INSERT OR UPDATE OR DELETE ON qry_achievement
    FOR EACH ROW EXECUTE FUNCTION qry_capture_kuzu_change();
CREATE TRIGGER qry_kuzu_contribution_change
    AFTER INSERT OR UPDATE OR DELETE ON qry_contribution
    FOR EACH ROW EXECUTE FUNCTION qry_capture_kuzu_change();
CREATE TRIGGER qry_kuzu_topic_change
    AFTER INSERT OR UPDATE OR DELETE ON qry_achievement_topic
    FOR EACH ROW EXECUTE FUNCTION qry_capture_kuzu_change();
CREATE TRIGGER qry_kuzu_organization_change
    AFTER INSERT OR UPDATE OR DELETE ON qry_contribution_org
    FOR EACH ROW EXECUTE FUNCTION qry_capture_kuzu_change();
