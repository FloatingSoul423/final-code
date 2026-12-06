package com.cognitanexus.core.catalog.infrastructure;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface FullTextLinkMapper {

  record Candidate(String url, String license) {}

  @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
  @Select(
      """
      SELECT current_record.payload ->> 'fullTextUrl' AS url,
             current_record.payload ->> 'fullTextLicense' AS license
      FROM (
        SELECT DISTINCT ON (r.source_id, r.source_record_id) r.id, r.catalog_revision, r.payload
        FROM core_achievement a
        JOIN core_achievement_source link ON link.achievement_id = a.id
        JOIN raw_source_record r ON r.id = link.source_record_id AND r.source_id = link.source_id
        JOIN raw_source_config config ON config.id = r.source_id
        WHERE a.id = #{id} AND a.type = 'PAPER' AND a.merged_into_id IS NULL
          AND a.visibility = 'PUBLIC' AND a.effective_status = 'EFFECTIVE'
          AND config.display_license_status = 'GRANTED'
          AND jsonb_exists_all(
                config.allowed_fields, ARRAY['fullTextUrl', 'fullTextLicense', 'fullTextOpenAccess'])
        ORDER BY r.source_id, r.source_record_id, r.catalog_revision DESC, r.id DESC
      ) current_record
      WHERE current_record.payload -> 'fullTextOpenAccess' = 'true'::jsonb
        AND jsonb_typeof(current_record.payload -> 'fullTextUrl') = 'string'
        AND jsonb_typeof(current_record.payload -> 'fullTextLicense') = 'string'
      ORDER BY current_record.catalog_revision DESC, current_record.id DESC
      LIMIT 32
      """)
  List<Candidate> listCurrent(@Param("id") String achievementId);
}
