package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.projection.application.ProjectionRepositories.InboxStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

class KuzuDeltaReader {

  private final InboxStore inbox;
  private final NamedParameterJdbcTemplate jdbc;
  private final String consumer;
  private final int maxRevisions;
  private final int maxWorks;
  private final int maxAuthorships;
  private final KuzuMetrics metrics;

  KuzuDeltaReader(
      InboxStore inbox,
      NamedParameterJdbcTemplate jdbc,
      String consumer,
      int maxRevisions,
      int maxWorks,
      int maxAuthorships,
      KuzuMetrics metrics) {
    this.inbox = inbox;
    this.jdbc = jdbc;
    this.consumer = consumer;
    this.maxRevisions = maxRevisions;
    this.maxWorks = maxWorks;
    this.maxAuthorships = maxAuthorships;
    this.metrics = metrics;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<KuzuDelta> read(KuzuSnapshotBuilder.Version base) {
    var progress = inbox.readProgress(consumer);
    long target = progress.publishedRevision();
    metrics.observePublished(target);
    if (!base.generation().equals(progress.activeGeneration()) || base.revision() > target) {
      throw new ReplayBlocked("active generation requires a new baseline");
    }
    if (base.revision() == target) {
      return Optional.empty();
    }
    long distance = target - base.revision();
    if (distance > maxRevisions) {
      throw new ReplayBlocked("revision backlog exceeds the replay budget");
    }
    var range =
        Map.of(
            "generation",
            base.generation(),
            "base",
            base.revision(),
            "target",
            target,
            "limit",
            maxWorks + 1);
    Long captured =
        jdbc.queryForObject(
            """
            SELECT count(*) FROM qry_kuzu_revision
            WHERE generation = :generation AND revision > :base AND revision <= :target
            """,
            range,
            Long.class);
    if (captured == null || captured != distance) {
      throw new ReplayBlocked("journal gap requires a new baseline");
    }
    List<String> ids =
        jdbc.queryForList(
            """
            SELECT DISTINCT work_id FROM qry_kuzu_change
            WHERE generation = :generation AND revision > :base AND revision <= :target
            ORDER BY work_id LIMIT :limit
            """,
            range,
            String.class);
    if (ids.size() > maxWorks) {
      throw new ReplayBlocked("work backlog exceeds the replay budget");
    }
    return Optional.of(
        new KuzuDelta(
            base,
            new KuzuSnapshotBuilder.Version(base.generation(), target),
            ids,
            readPublicWorks(base.generation(), ids),
            Map.of(),
            readPublicCitations(base.generation(), ids)));
  }

  private List<KuzuDelta.CitationEdge> readPublicCitations(String generation, List<String> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    var parameters = Map.of("generation", generation, "ids", ids);
    return jdbc.query(
        """
        SELECT DISTINCT e.citing_achievement_id, e.cited_achievement_id
        FROM qry_citation_edge e
        JOIN qry_achievement a
          ON a.generation = e.generation AND a.achievement_id = e.citing_achievement_id
         AND a.visibility = 'PUBLIC' AND a.effective_status = 'EFFECTIVE'
        JOIN qry_achievement b
          ON b.generation = e.generation AND b.achievement_id = e.cited_achievement_id
         AND b.visibility = 'PUBLIC' AND b.effective_status = 'EFFECTIVE'
        WHERE e.generation = :generation
          AND (e.citing_achievement_id IN (:ids) OR e.cited_achievement_id IN (:ids))
        ORDER BY e.citing_achievement_id, e.cited_achievement_id
        """,
        parameters,
        (row, ignored) -> new KuzuDelta.CitationEdge(row.getString(1), row.getString(2)));
  }

  private Map<String, KuzuDelta.Work> readPublicWorks(String generation, List<String> ids) {
    if (ids.isEmpty()) {
      return Map.of();
    }
    var parameters = Map.of("generation", generation, "ids", ids, "limit", maxAuthorships + 1);
    List<AuthorRow> authors =
        jdbc.query(
            """
            SELECT c.achievement_id, c.scholar_id
            FROM qry_contribution c JOIN qry_achievement a USING (generation, achievement_id)
            WHERE a.generation = :generation AND a.achievement_id IN (:ids)
              AND a.visibility = 'PUBLIC' AND a.effective_status = 'EFFECTIVE' AND a.type = 'PAPER'
              AND c.role = 'AUTHOR' AND c.relation_state IN ('AUTO', 'SELF_CONFIRMED')
            ORDER BY c.achievement_id, c.scholar_id LIMIT :limit
            """,
            parameters,
            (row, ignored) -> new AuthorRow(row.getString(1), row.getString(2)));
    if (authors.size() > maxAuthorships) {
      throw new ReplayBlocked("authorship backlog exceeds the replay budget");
    }
    Map<String, List<String>> byWork = new HashMap<>();
    for (var row : authors) {
      byWork.computeIfAbsent(row.workId(), ignored -> new ArrayList<>()).add(row.scholarId());
    }
    return jdbc.query(
        """
        SELECT a.achievement_id, a.title, a.abstract_text, a.type, a.data_nature,
               ARRAY(SELECT t.topic_id FROM qry_achievement_topic t
                     WHERE t.generation = a.generation AND t.achievement_id = a.achievement_id
                     ORDER BY t.topic_id),
               ARRAY(SELECT DISTINCT o.organization FROM qry_contribution_org o
                     WHERE o.generation = a.generation AND o.achievement_id = a.achievement_id
                     ORDER BY o.organization), a.publication_year
        FROM qry_achievement a
        WHERE a.generation = :generation AND a.achievement_id IN (:ids)
          AND a.visibility = 'PUBLIC' AND a.effective_status = 'EFFECTIVE'
        """,
        parameters,
        rows -> {
          Map<String, KuzuDelta.Work> works = new LinkedHashMap<>();
          while (rows.next()) {
            String id = rows.getString(1);
            works.put(
                id,
                new KuzuDelta.Work(
                    rows.getString(2),
                    rows.getString(3),
                    rows.getString(4),
                    rows.getString(5),
                    rows.getObject(8, Integer.class),
                    byWork.getOrDefault(id, List.of()),
                    stringArray(rows.getArray(6)),
                    stringArray(rows.getArray(7))));
          }
          return works;
        });
  }

  private static List<String> stringArray(java.sql.Array array) throws java.sql.SQLException {
    try {
      return List.of((String[]) array.getArray());
    } finally {
      array.free();
    }
  }

  private record AuthorRow(String workId, String scholarId) {}

  static final class ReplayBlocked extends RuntimeException {
    ReplayBlocked(String message) {
      super(message);
    }
  }
}
