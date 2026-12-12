package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.platform.scope.DataNatureScope;
import com.cognitanexus.sharedkernel.BusinessException;
import com.ladybugdb.Connection;
import com.ladybugdb.Value;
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
    return facets(
        connection,
        generation,
        revision,
        dataNature,
        limit,
        KuzuSnapshotBuilder.readCapabilities(connection));
  }

  static Facets facets(
      Connection connection,
      String generation,
      long revision,
      String dataNature,
      int limit,
      KuzuSnapshotBuilder.SnapshotCapabilities caps) {
    if (limit < 1 || limit > MAX_FACET_LIMIT) {
      throw BusinessException.invalidArgument("分面 limit 必须在 1 到 " + MAX_FACET_LIMIT + " 之间");
    }
    String nature = DataNatureScope.label(DataNatureScope.normalize(dataNature));
    boolean unfiltered = "ALL".equals(nature) || (caps.allReal() && "REAL".equals(nature));
    List<FacetBucket> types =
        bucketQuery(
            connection,
            unfiltered
                ? """
                  MATCH (w:Work)
                  RETURN w.kind AS label, count(*) AS cnt
                  ORDER BY cnt DESC, label ASC
                  LIMIT $limit
                  """
                : """
                  MATCH (w:Work)
                  WHERE w.nature = $nature
                  RETURN w.kind AS label, count(*) AS cnt
                  ORDER BY cnt DESC, label ASC
                  LIMIT $limit
                  """,
            unfiltered ? null : nature,
            limit);
    List<FacetBucket> topics =
        caps.graphScopes()
            ? bucketQuery(
                connection,
                unfiltered
                    ? """
                      MATCH (w:Work)
                      WHERE size(w.topic_ids) > 0
                      UNWIND w.topic_ids AS t
                      RETURN t AS label, count(*) AS cnt
                      ORDER BY cnt DESC, label ASC
                      LIMIT $limit
                      """
                    : """
                      MATCH (w:Work)
                      WHERE w.nature = $nature AND size(w.topic_ids) > 0
                      UNWIND w.topic_ids AS t
                      RETURN t AS label, count(*) AS cnt
                      ORDER BY cnt DESC, label ASC
                      LIMIT $limit
                      """,
                unfiltered ? null : nature,
                limit)
            : List.of();
    List<FacetBucket> organizations =
        caps.graphScopes()
            ? bucketQuery(
                connection,
                unfiltered
                    ? """
                      MATCH (w:Work)
                      WHERE size(w.organizations) > 0
                      UNWIND w.organizations AS o
                      RETURN o AS label, count(*) AS cnt
                      ORDER BY cnt DESC, label ASC
                      LIMIT $limit
                      """
                    : """
                      MATCH (w:Work)
                      WHERE w.nature = $nature AND size(w.organizations) > 0
                      UNWIND w.organizations AS o
                      RETURN o AS label, count(*) AS cnt
                      ORDER BY cnt DESC, label ASC
                      LIMIT $limit
                      """,
                unfiltered ? null : nature,
                limit)
            : List.of();
    List<YearBucket> years =
        caps.searchYears() ? yearQuery(connection, unfiltered ? null : nature, limit) : List.of();
    return new Facets(generation, revision, nature, types, topics, organizations, years);
  }

  static Overview overview(
      Connection connection, String generation, long revision, String dataNature) {
    return overview(
        connection,
        generation,
        revision,
        dataNature,
        KuzuSnapshotBuilder.readCapabilities(connection),
        false);
  }

  static Overview overview(
      Connection connection,
      String generation,
      long revision,
      String dataNature,
      KuzuSnapshotBuilder.SnapshotCapabilities caps,
      boolean readOnlySnapshot) {
    String nature = DataNatureScope.label(DataNatureScope.normalize(dataNature));
    boolean unfiltered = "ALL".equals(nature) || (caps.allReal() && "REAL".equals(nature));
    long totalWorks =
        unfiltered
            ? KuzuCypher.count(connection, "MATCH (:Work)")
            : scalarCount(
                connection, "MATCH (w:Work) WHERE w.nature = $nature RETURN count(*)", nature);
    long distinctScholars =
        unfiltered && readOnlySnapshot
            ? KuzuCypher.count(connection, "MATCH (:Scholar)")
            : (unfiltered
                ? scalarCountUnfiltered(
                    connection,
                    "MATCH (s:Scholar)-[:Authored]->(:Work) RETURN count(DISTINCT s.id)")
                : scalarCount(
                    connection,
                    """
                    MATCH (s:Scholar)-[:Authored]->(w:Work)
                    WHERE w.nature = $nature
                    RETURN count(DISTINCT s.id)
                    """,
                    nature));
    long qualifiedAuthorships =
        unfiltered
            ? KuzuCypher.count(connection, "MATCH (:Scholar)-[:Authored]->(:Work)")
            : scalarCount(
                connection,
                """
                MATCH (:Scholar)-[:Authored]->(w:Work)
                WHERE w.nature = $nature
                RETURN count(*)
                """,
                nature);
    Long citations =
        caps.citations()
            ? (unfiltered
                ? KuzuCypher.count(connection, "MATCH (:Work)-[:Cites]->(:Work)")
                : scalarCount(
                    connection,
                    """
                    MATCH (a:Work)-[:Cites]->(b:Work)
                    WHERE a.nature = $nature AND b.nature = $nature
                    RETURN count(*)
                    """,
                    nature))
            : null;
    Map<String, Long> byType = new LinkedHashMap<>();
    for (FacetBucket bucket :
        bucketQuery(
            connection,
            unfiltered
                ? """
                  MATCH (w:Work)
                  RETURN w.kind AS label, count(*) AS cnt
                  ORDER BY label ASC
                  LIMIT $limit
                  """
                : """
                  MATCH (w:Work)
                  WHERE w.nature = $nature
                  RETURN w.kind AS label, count(*) AS cnt
                  ORDER BY label ASC
                  LIMIT $limit
                  """,
            unfiltered ? null : nature,
            10)) {
      byType.put(bucket.value(), bucket.count());
    }
    List<YearBucket> byYear =
        caps.searchYears() ? yearQuery(connection, unfiltered ? null : nature, 50) : List.of();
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

  private static long scalarCountUnfiltered(Connection connection, String cypher) {
    try (var result = connection.query(cypher)) {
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
      Connection connection, String cypher, String natureFilter, int limit) {
    try (var cap = new Value((long) limit);
        var scope = natureFilter == null ? null : new Value(natureFilter);
        var statement = connection.prepare(cypher);
        var result =
            connection.execute(
                statement,
                scope == null ? Map.of("limit", cap) : Map.of("nature", scope, "limit", cap))) {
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

  private static List<YearBucket> yearQuery(Connection connection, String natureFilter, int limit) {
    String cypher =
        natureFilter == null
            ? """
              MATCH (w:Work)
              WHERE w.publication_year IS NOT NULL
              RETURN w.publication_year AS yr, count(*) AS cnt
              ORDER BY yr DESC
              LIMIT $limit
              """
            : """
              MATCH (w:Work)
              WHERE w.nature = $nature AND w.publication_year IS NOT NULL
              RETURN w.publication_year AS yr, count(*) AS cnt
              ORDER BY yr DESC
              LIMIT $limit
              """;
    try (var cap = new Value((long) limit);
        var scope = natureFilter == null ? null : new Value(natureFilter);
        var statement = connection.prepare(cypher);
        var result =
            connection.execute(
                statement,
                scope == null ? Map.of("limit", cap) : Map.of("nature", scope, "limit", cap))) {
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
