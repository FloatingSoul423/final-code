package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.consistency.PublicBarrierGuard;
import com.cognitanexus.query.platform.scope.DataNatureScope;
import com.cognitanexus.sharedkernel.BusinessException;
import com.ladybugdb.Connection;
import com.ladybugdb.LbugList;
import com.ladybugdb.Value;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class KuzuWorkLookup {

  private static final int MAX_RETURNED_AUTHORS = 200;

  private final PublicBarrierGuard guard;
  private final KuzuSnapshots snapshots;
  private final KuzuIdBloom bloom;

  KuzuWorkLookup(PublicBarrierGuard guard, KuzuSnapshots snapshots, KuzuIdBloom bloom) {
    this.guard = guard;
    this.snapshots = snapshots;
    this.bloom = bloom;
  }

  Work find(String id, String dataNature) {
    if (id.isBlank() || id.length() > 160) {
      throw BusinessException.invalidArgument("成果 ID 无效");
    }
    String nature = DataNatureScope.label(DataNatureScope.normalize(dataNature));
    var barrier = guard.assertPubliclyServed();
    String generation = barrier.activeGeneration();
    long revision = barrier.publishedRevision();
    String snapshot = snapshots.snapshotId(generation, revision);
    if (bloom.definitelyAbsent(snapshot, revision, id)) {
      throw missing();
    }
    return snapshots.readFastSession(
        generation,
        revision,
        snapshot,
        session -> find(session.connection(), id, nature, revision, session.capabilities()));
  }

  static Work find(Connection connection, String id, String nature, long revision) {
    return find(connection, id, nature, revision, KuzuSnapshotBuilder.readCapabilities(connection));
  }

  static Work find(
      Connection connection,
      String id,
      String nature,
      long revision,
      KuzuSnapshotBuilder.SnapshotCapabilities caps) {
    boolean withScopes = caps.graphScopes();
    boolean withYears = caps.searchYears();
    boolean withFullText = caps.fullText();
    boolean withCitations = caps.citations();
    boolean unfiltered = "ALL".equals(nature) || (caps.allReal() && "REAL".equals(nature));

    StringBuilder cypher =
        new StringBuilder(
            "MATCH (w:Work {id:$id}) WHERE $nature = 'ALL' OR w.nature = $nature RETURN w.title, w.abstract_text, w.kind, w.nature");
    if (withScopes) {
      cypher.append(", w.topic_ids, w.organizations");
    }
    if (withYears) {
      cypher.append(", w.publication_year");
    }
    if (withFullText) {
      cypher.append(", w.full_text_url_compact");
    }

    String titleValue;
    String abstractTextValue = null;
    String typeValue;
    String natureValue;
    List<String> topics = List.of();
    List<String> organizations = List.of();
    Integer publicationYear = null;
    String fullTextUrl = null;

    try (var statement = connection.prepare(cypher.toString());
        var work = new Value(id);
        var scope = new Value(nature);
        var result = connection.execute(statement, Map.of("id", work, "nature", scope))) {
      KuzuCypher.check(result);
      if (!result.hasNext()) {
        throw missing();
      }
      try (var row = result.getNext();
          var title = row.getValue(0);
          var abs = row.getValue(1);
          var type = row.getValue(2);
          var dataNature = row.getValue(3)) {
        titleValue = title.getValue();
        if (!abs.isNull()) {
          String rawAbs = abs.getValue();
          if (rawAbs != null && !rawAbs.isBlank()) {
            abstractTextValue = rawAbs;
          }
        }
        typeValue = type.getValue();
        natureValue = dataNature.getValue();
        int col = 4;
        if (withScopes) {
          try (var topicVal = row.getValue(col++);
              var orgVal = row.getValue(col++)) {
            topics = extractStrings(topicVal);
            organizations = extractStrings(orgVal);
          }
        }
        if (withYears) {
          try (var yearVal = row.getValue(col++)) {
            if (!yearVal.isNull()) {
              Number n = yearVal.getValue();
              publicationYear = n.intValue();
            }
          }
        }
        if (withFullText) {
          try (var compact = row.getValue(col)) {
            if (!compact.isNull()) {
              fullTextUrl = KuzuUrlCodec.decodeCompact(compact.getValue());
            }
          }
        }
      }
    }

    AuthorSummary authorSummary = loadAuthors(connection, id);
    Long inSiteCitedCount = null;
    Long inSiteReferenceCount = null;
    if (withCitations) {
      inSiteCitedCount =
          unfiltered
              ? countCitationsFast(
                  connection, "MATCH (:Work)-[:Cites]->(w:Work {id:$id}) RETURN count(*)", id)
              : countCitations(
                  connection,
                  "MATCH (c:Work)-[:Cites]->(w:Work {id:$id}) WHERE c.nature = $nature RETURN count(*)",
                  id,
                  nature);
      inSiteReferenceCount =
          unfiltered
              ? countCitationsFast(
                  connection, "MATCH (w:Work {id:$id})-[:Cites]->(:Work) RETURN count(*)", id)
              : countCitations(
                  connection,
                  "MATCH (w:Work {id:$id})-[:Cites]->(r:Work) WHERE r.nature = $nature RETURN count(*)",
                  id,
                  nature);
    }

    KuzuUrlCodec.SourceLink sourceLink = KuzuUrlCodec.deriveSource(id);

    return new Work(
        id,
        titleValue,
        abstractTextValue,
        typeValue,
        natureValue,
        publicationYear,
        revision,
        fullTextUrl,
        sourceLink == null ? null : sourceLink.sourceName(),
        sourceLink == null ? null : sourceLink.sourceUrl(),
        authorSummary.authors(),
        authorSummary.totalCount(),
        authorSummary.truncated(),
        topics,
        organizations,
        inSiteCitedCount,
        inSiteReferenceCount);
  }

  private static AuthorSummary loadAuthors(Connection connection, String workId) {
    List<String> authors = new ArrayList<>();
    try (var statement =
            connection.prepare(
                "MATCH (s:Scholar)-[:Authored]->(w:Work {id:$id}) RETURN s.id ORDER BY s.id LIMIT $limit");
        var idVal = new Value(workId);
        var limitVal = new Value((long) MAX_RETURNED_AUTHORS + 1);
        var result = connection.execute(statement, Map.of("id", idVal, "limit", limitVal))) {
      KuzuCypher.check(result);
      while (result.hasNext()) {
        try (var row = result.getNext();
            var scholarId = row.getValue(0)) {
          authors.add(scholarId.getValue());
        }
      }
    }
    if (authors.size() <= MAX_RETURNED_AUTHORS) {
      return new AuthorSummary(List.copyOf(authors), authors.size(), false);
    }
    long total = countExactAuthors(connection, workId);
    return new AuthorSummary(List.copyOf(authors.subList(0, MAX_RETURNED_AUTHORS)), total, true);
  }

  private static long countExactAuthors(Connection connection, String workId) {
    try (var statement =
            connection.prepare("MATCH (s:Scholar)-[:Authored]->(w:Work {id:$id}) RETURN count(*)");
        var idVal = new Value(workId);
        var result = connection.execute(statement, Map.of("id", idVal))) {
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

  private static long countCitationsFast(Connection connection, String cypher, String workId) {
    try (var statement = connection.prepare(cypher);
        var idVal = new Value(workId);
        var result = connection.execute(statement, Map.of("id", idVal))) {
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

  private static long countCitations(
      Connection connection, String cypher, String workId, String nature) {
    try (var statement = connection.prepare(cypher);
        var idVal = new Value(workId);
        var scopeVal = new Value(nature);
        var result = connection.execute(statement, Map.of("id", idVal, "nature", scopeVal))) {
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

  private static List<String> extractStrings(Value listValue) {
    if (listValue == null || listValue.isNull()) {
      return List.of();
    }
    LbugList list = new LbugList(listValue);
    long size = list.getListSize();
    if (size <= 0) {
      return List.of();
    }
    List<String> out = new ArrayList<>((int) size);
    for (long i = 0; i < size; i++) {
      try (var item = list.getListElement(i)) {
        if (!item.isNull()) {
          String text = item.getValue();
          if (text != null && !text.isBlank()) {
            out.add(text);
          }
        }
      }
    }
    return List.copyOf(out);
  }

  private static BusinessException missing() {
    return BusinessException.notFound("没有可公开的索引成果");
  }

  private record AuthorSummary(List<String> authors, long totalCount, boolean truncated) {}

  record Work(
      String id,
      String title,
      String abstractText,
      String type,
      String dataNature,
      Integer publicationYear,
      long publishedRevision,
      String fullTextUrl,
      String sourceName,
      String sourceUrl,
      List<String> authors,
      long authorCount,
      boolean authorsTruncated,
      List<String> topics,
      List<String> organizations,
      Long inSiteCitedCount,
      Long inSiteReferenceCount) {}
}
