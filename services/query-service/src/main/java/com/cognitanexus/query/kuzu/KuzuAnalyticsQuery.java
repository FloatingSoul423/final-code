package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.platform.scope.DataNatureScope;
import com.cognitanexus.sharedkernel.BusinessException;
import com.kuzudb.Connection;
import com.kuzudb.Value;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Kùzu 公开分面与统计概览查询，与 PostgreSQL 读模型共用同一套公开屏障和口径规则。 */
final class KuzuAnalyticsQuery {

  private static final int MAX_FACET_LIMIT = 100;

  private KuzuAnalyticsQuery() {}

  static Facets facets(
      Connection connection, String generation, long revision, String dataNature, int limit) {
    if (limit < 1 || limit > MAX_FACET_LIMIT) {
      throw BusinessException.invalidArgument("分面 limit 必须在 1 到 " + MAX_FACET_LIMIT + " 之间");
    }
    String nature = DataNatureScope.label(DataNatureScope.normalize(dataNature));
    List<FacetBucket> types =
        bucketQuery(
            connection,
            """
            MATCH (w:Work)
            WHERE $nature = 'ALL' OR w.nature = $nature
            RETURN w.kind AS label, count(*) AS cnt
            ORDER BY cnt DESC, label ASC
            LIMIT $limit
            """,
            nature,
            limit);
    List<FacetBucket> topics =
        KuzuSnapshotBuilder.hasGraphScopes(connection)
            ? bucketQuery(
                connection,
                """
                MATCH (w:Work)
                WHERE ($nature = 'ALL' OR w.nature = $nature) AND size(w.topic_ids) > 0
                UNWIND w.topic_ids AS t
                RETURN t AS label, count(*) AS cnt
                ORDER BY cnt DESC, label ASC
                LIMIT $limit
                """,
                nature,
                limit)
            : List.of();
    List<FacetBucket> organizations =
        KuzuSnapshotBuilder.hasGraphScopes(connection)
            ? bucketQuery(
                connection,
                """
                MATCH (w:Work)
                WHERE ($nature = 'ALL' OR w.nature = $nature) AND size(w.organizations) > 0
                UNWIND w.organizations AS o
                RETURN o AS label, count(*) AS cnt
                ORDER BY cnt DESC, label ASC
                LIMIT $limit
                """,
                nature,
                limit)
            : List.of();
    List<YearBucket> years =
        KuzuSnapshotBuilder.hasSearchYears(connection)
            ? yearQuery(connection, nature, limit)
            : List.of();
    return new Facets(generation, revision, nature, types, topics, organizations, years);
  }

  static Overview overview(
      Connection connection, String generation, long revision, String dataNature) {
    String nature = DataNatureScope.label(DataNatureScope.normalize(dataNature));
    long totalWorks =
        scalarCount(
            connection,
            "MATCH (w:Work) WHERE $nature = 'ALL' OR w.nature = $nature RETURN count(*)",
            nature);
    long distinctScholars =
        scalarCount(
            connection,
            """
            MATCH (s:Scholar)-[:Authored]->(w:Work)
            WHERE $nature = 'ALL' OR w.nature = $nature
            RETURN count(DISTINCT s.id)
            """,
            nature);
    long qualifiedAuthorships =
        scalarCount(
            connection,
            """
            MATCH (:Scholar)-[:Authored]->(w:Work)
            WHERE $nature = 'ALL' OR w.nature = $nature
            RETURN count(*)
            """,
            nature);
    Long citations =
        KuzuSnapshotBuilder.hasCitations(connection)
            ? scalarCount(
                connection,
                """
                MATCH (a:Work)-[:Cites]->(b:Work)
                WHERE ($nature = 'ALL' OR a.nature = $nature)
                  AND ($nature = 'ALL' OR b.nature = $nature)
                RETURN count(*)
                """,
                nature)
            : null;
    Map<String, Long> byType = new LinkedHashMap<>();
    for (FacetBucket bucket :
        bucketQuery(
            connection,
            """
            MATCH (w:Work)
            WHERE $nature = 'ALL' OR w.nature = $nature
            RETURN w.kind AS label, count(*) AS cnt
            ORDER BY label ASC
            LIMIT $limit
            """,
            nature,
            10)) {
      byType.put(bucket.value(), bucket.count());
    }
    List<YearBucket> byYear =
        KuzuSnapshotBuilder.hasSearchYears(connection)
            ? yearQuery(connection, nature, 50)
            : List.of();
    return new Overview(
        generation,
        revision,
        nature,
        totalWorks,
        distinctScholars,
        qualifiedAuthorships,
        citations,
        byType,
        byYear);
  }

  private static long scalarCount(Connection connection, String cypher, String nature) {
    try (var scope = new Value(nature);
        var statement = connection.prepare(cypher);
        var result = connection.execute(statement, Map.of("nature", scope))) {
      KuzuCypher.check(result);
      if (!result.hasNext()) {
        return 0L;
      }
      try (var row = result.getNext();
          var val = row.getValue(0)) {
        Number num = val.getValue();
        return num.longValue();
      }
    }
  }

  private static List<FacetBucket> bucketQuery(
      Connection connection, String cypher, String nature, int limit) {
    try (var scope = new Value(nature);
        var cap = new Value((long) limit);
        var statement = connection.prepare(cypher);
        var result = connection.execute(statement, Map.of("nature", scope, "limit", cap))) {
      KuzuCypher.check(result);
      List<FacetBucket> rows = new ArrayList<>();
      while (result.hasNext()) {
        try (var row = result.getNext();
            var label = row.getValue(0);
            var count = row.getValue(1)) {
          Number num = count.getValue();
          rows.add(new FacetBucket(label.getValue(), num.longValue()));
        }
      }
      return List.copyOf(rows);
    }
  }

  private static List<YearBucket> yearQuery(Connection connection, String nature, int limit) {
    try (var scope = new Value(nature);
        var cap = new Value((long) limit);
        var statement =
            connection.prepare(
                """
                MATCH (w:Work)
                WHERE ($nature = 'ALL' OR w.nature = $nature) AND w.publication_year IS NOT NULL
                RETURN w.publication_year AS yr, count(*) AS cnt
                ORDER BY yr DESC
                LIMIT $limit
                """);
        var result = connection.execute(statement, Map.of("nature", scope, "limit", cap))) {
      KuzuCypher.check(result);
      List<YearBucket> rows = new ArrayList<>();
      while (result.hasNext()) {
        try (var row = result.getNext();
            var yr = row.getValue(0);
            var count = row.getValue(1)) {
          Number yearNum = yr.getValue();
          Number cntNum = count.getValue();
          rows.add(new YearBucket(yearNum.intValue(), cntNum.longValue()));
        }
      }
      return List.copyOf(rows);
    }
  }

  record FacetBucket(String value, long count) {}

  record YearBucket(int year, long count) {}

  record Facets(
      String generation,
      long publishedRevision,
      String dataNatureScope,
      List<FacetBucket> types,
      List<FacetBucket> topics,
      List<FacetBucket> organizations,
      List<YearBucket> years) {}

  record Overview(
      String generation,
      long publishedRevision,
      String dataNatureScope,
      long totalAchievements,
      long distinctScholars,
      long qualifiedAuthorships,
      Long inSiteCitations,
      Map<String, Long> byType,
      List<YearBucket> byYear) {}
}
