package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.consistency.PublicBarrierGuard.BarrierSnapshot;
import com.cognitanexus.query.kuzu.KuzuSnapshots.Hit;
import com.cognitanexus.query.kuzu.KuzuSnapshots.SearchHits;
import com.cognitanexus.query.platform.util.Digests;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Semaphore;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 查询缓存只接受已通过公开屏障的请求。缓存键绑定快照、修订、检索规则与作用域。 */
class KuzuSearchCache {

  private static final int MAX_REDIS_JSON_LENGTH = 65_536;
  private static final Duration REDIS_RETRY_DELAY = Duration.ofSeconds(5);

  private final KuzuSnapshots snapshots;
  private final ObjectMapper json;
  private final StringRedisTemplate redis;
  private final int maxEntries;
  private final Duration ttl;
  private final LinkedHashMap<String, Entry> local = new LinkedHashMap<>(16, 0.75f, true);
  private final Semaphore redisPermits = new Semaphore(2);
  private volatile long redisRetryAfter = Long.MIN_VALUE;

  KuzuSearchCache(
      KuzuSnapshots snapshots,
      ObjectMapper json,
      StringRedisTemplate redis,
      int maxEntries,
      Duration ttl) {
    this.snapshots = snapshots;
    this.json = json;
    this.redis = redis;
    this.maxEntries = maxEntries;
    this.ttl = ttl;
  }

  List<Hit> search(
      BarrierSnapshot barrier,
      String snapshot,
      KuzuSearchQuery query,
      KuzuSearchPageService.Cursor cursor) {
    return searchWithMode(barrier, snapshot, query, cursor).hits();
  }

  SearchHits searchWithMode(
      BarrierSnapshot barrier,
      String snapshot,
      KuzuSearchQuery query,
      KuzuSearchPageService.Cursor cursor) {
    String generation = barrier.activeGeneration();
    long revision = barrier.publishedRevision();
    int limit = query.limit() + 1;
    String after =
        cursor == null
            ? "first"
            : Digests.of(
                Double.toHexString(cursor.score()),
                cursor.workId(),
                String.valueOf(cursor.conjunctive()),
                String.valueOf(cursor.luceneDocId()));
    String engine = snapshots.isLuceneActive() ? "v4l" : "v4k";
    String key =
        "cn:query:kuzu:bm25:"
            + engine
            + ":"
            + snapshot
            + ":"
            + revision
            + ":"
            + query.digest()
            + ":"
            + after;
    SearchHits result = localHit(key);
    if (result != null) {
      return result;
    }
    result = redisHit(key, limit);
    if (result != null) {
      remember(key, result);
      return result;
    }
    result = snapshots.searchWithMode(generation, revision, snapshot, query, cursor, limit);
    remember(key, result);
    rememberInRedis(key, result);
    return result;
  }

  private synchronized SearchHits localHit(String key) {
    Entry entry = local.get(key);
    if (entry == null) {
      return null;
    }
    if (System.nanoTime() - entry.cachedAt() >= ttl.toNanos()) {
      local.remove(key);
      return null;
    }
    return entry.outcome();
  }

  private synchronized void remember(String key, SearchHits outcome) {
    if (maxEntries == 0) {
      return;
    }
    local.put(key, new Entry(System.nanoTime(), outcome));
    if (local.size() > maxEntries) {
      local.pollFirstEntry();
    }
  }

  private SearchHits redisHit(String key, int limit) {
    if (!canUseRedis()) {
      return null;
    }
    try {
      String payload = redis.opsForValue().get(key);
      if (payload == null || payload.length() > MAX_REDIS_JSON_LENGTH) {
        return null;
      }
      SearchHits outcome = json.readValue(payload, SearchHits.class);
      if (outcome == null
          || outcome.hits() == null
          || outcome.hits().size() > limit
          || outcome.hits().stream()
              .anyMatch(
                  hit ->
                      hit == null
                          || hit.id() == null
                          || hit.id().isBlank()
                          || !Double.isFinite(hit.score()))) {
        return null;
      }
      List<Integer> docIds = outcome.docIds() == null ? List.of() : List.copyOf(outcome.docIds());
      return new SearchHits(List.copyOf(outcome.hits()), outcome.conjunctive(), docIds);
    } catch (JsonProcessingException ex) {
      return null;
    } catch (DataAccessException ex) {
      pauseRedis();
      return null;
    } finally {
      redisPermits.release();
    }
  }

  private void rememberInRedis(String key, SearchHits outcome) {
    if (!canUseRedis()) {
      return;
    }
    try {
      String payload = json.writeValueAsString(outcome);
      if (payload.length() <= MAX_REDIS_JSON_LENGTH) {
        redis.opsForValue().set(key, payload, ttl);
      }
    } catch (JsonProcessingException | DataAccessException ex) {
      pauseRedis();
    } finally {
      redisPermits.release();
    }
  }

  private boolean canUseRedis() {
    return redis != null && System.nanoTime() >= redisRetryAfter && redisPermits.tryAcquire();
  }

  private void pauseRedis() {
    redisRetryAfter = System.nanoTime() + REDIS_RETRY_DELAY.toNanos();
  }

  private record Entry(long cachedAt, SearchHits outcome) {}
}
