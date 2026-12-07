package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.consistency.PublicBarrierGuard;
import com.cognitanexus.query.kuzu.KuzuSnapshots.Hit;
import com.cognitanexus.sharedkernel.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Base64;
import java.util.List;

/** 公共和内部入口共用同一套公开屏障与分页。 */
class KuzuSearchPageService {

  private static final String RULE_VERSION = "BM25_V1";
  private final PublicBarrierGuard guard;
  private final KuzuSnapshots snapshots;
  private final KuzuSearchCache cache;
  private final ObjectMapper json;
  private final KuzuMetrics metrics;

  KuzuSearchPageService(
      PublicBarrierGuard guard,
      KuzuSnapshots snapshots,
      KuzuSearchCache cache,
      ObjectMapper json,
      KuzuMetrics metrics) {
    this.guard = guard;
    this.snapshots = snapshots;
    this.cache = cache;
    this.json = json;
    this.metrics = metrics;
  }

  Page search(KuzuSearchQuery query, String cursorToken) {
    long started = System.nanoTime();
    try {
      return searchPage(query, cursorToken);
    } finally {
      metrics.recordSearch(System.nanoTime() - started);
    }
  }

  private Page searchPage(KuzuSearchQuery query, String cursorToken) {
    var barrier = guard.assertPubliclyServed();
    var generation = barrier.activeGeneration();
    long revision = barrier.publishedRevision();
    String snapshot = snapshots.snapshotId(generation, revision);
    String version = RULE_VERSION + ":" + snapshot + ":" + revision + ":" + query.digest();
    Cursor cursor = decode(cursorToken);
    if (cursor != null && !version.equals(cursor.queryVersion())) {
      throw BusinessException.versionConflict("索引版本或检索条件已经改变，请从第一页重新检索");
    }
    KuzuSnapshots.SearchHits outcome = cache.searchWithMode(barrier, snapshot, query, cursor);
    List<Hit> found = outcome.hits();
    boolean more = found.size() > query.limit();
    List<Hit> items = more ? List.copyOf(found.subList(0, query.limit())) : found;
    Integer lastDocId =
        more && outcome.docIds() != null && outcome.docIds().size() >= items.size()
            ? outcome.docIds().get(items.size() - 1)
            : null;
    String next =
        more
            ? encode(
                new Cursor(
                    version,
                    items.getLast().score(),
                    items.getLast().id(),
                    outcome.conjunctive(),
                    lastDocId))
            : null;
    return new Page(generation, revision, query.nature(), RULE_VERSION, version, items, next);
  }

  private Cursor decode(String token) {
    if (token == null) {
      return null;
    }
    if (token.length() > 2048) {
      throw BusinessException.invalidArgument("游标格式无效");
    }
    try {
      var cursor = json.readValue(Base64.getUrlDecoder().decode(token), Cursor.class);
      if (cursor == null
          || cursor.queryVersion() == null
          || cursor.workId() == null
          || cursor.workId().isBlank()
          || !Double.isFinite(cursor.score())) {
        throw BusinessException.invalidArgument("游标格式无效");
      }
      return cursor;
    } catch (IOException | IllegalArgumentException ex) {
      throw BusinessException.invalidArgument("游标格式无效");
    }
  }

  private String encode(Cursor cursor) {
    try {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(cursor));
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("Unable to encode a Kuzu query cursor", ex);
    }
  }

  record Cursor(
      String queryVersion, double score, String workId, Boolean conjunctive, Integer luceneDocId) {
    Cursor(String queryVersion, double score, String workId) {
      this(queryVersion, score, workId, null, null);
    }

    Cursor(String queryVersion, double score, String workId, Boolean conjunctive) {
      this(queryVersion, score, workId, conjunctive, null);
    }
  }

  record Page(
      String generation,
      long publishedRevision,
      String dataNatureScope,
      String ruleVersion,
      String queryVersion,
      List<Hit> items,
      String nextCursor) {}
}
