package com.cognitanexus.query.kuzu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cognitanexus.query.consistency.PublicBarrierGuard.BarrierSnapshot;
import com.cognitanexus.query.kuzu.KuzuSnapshots.Hit;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

class KuzuSearchCacheTest {

  @Test
  void isolatesScopesAndSnapshotRevisions() {
    var snapshots = mock(KuzuSnapshots.class);
    var cache = new KuzuSearchCache(snapshots, new ObjectMapper(), null, 8, Duration.ofSeconds(20));
    var reality = new KuzuSearchQuery("graph", "REAL", "PAPER", null, null, 1);
    var all = new KuzuSearchQuery("graph", "ALL", "PAPER", null, null, 1);
    var real = new Hit("real", 1.0, "Graph", "PAPER", "REAL");
    var sample = new Hit("sample", 1.0, "Graph", "PAPER", "SIMULATED");
    when(snapshots.searchWithMode("gen", 1, "a", reality, null, 2))
        .thenReturn(new KuzuSnapshots.SearchHits(List.of(real), false));
    when(snapshots.searchWithMode("gen", 1, "a", all, null, 2))
        .thenReturn(new KuzuSnapshots.SearchHits(List.of(real, sample), false));
    when(snapshots.searchWithMode("gen", 2, "a", reality, null, 2))
        .thenReturn(new KuzuSnapshots.SearchHits(List.of(), false));

    assertThat(cache.search(barrier(1), "a", reality, null)).containsExactly(real);
    assertThat(cache.search(barrier(1), "a", reality, null)).containsExactly(real);
    assertThat(cache.search(barrier(1), "a", all, null)).containsExactly(real, sample);
    assertThat(cache.search(barrier(2), "a", reality, null)).isEmpty();
    verify(snapshots, times(1)).searchWithMode("gen", 1, "a", reality, null, 2);
  }

  @Test
  void redisFailureLeavesNativeQueriesAvailable() {
    var snapshots = mock(KuzuSnapshots.class);
    var redis = mock(StringRedisTemplate.class);
    var cache =
        new KuzuSearchCache(snapshots, new ObjectMapper(), redis, 0, Duration.ofSeconds(20));
    var query = new KuzuSearchQuery("graph", "REAL", null, null, null, 1);
    when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("test unavailable"));
    when(snapshots.searchWithMode("gen", 1, "a", query, null, 2))
        .thenReturn(new KuzuSnapshots.SearchHits(List.of(), false));

    assertThat(cache.search(barrier(1), "a", query, null)).isEmpty();
    assertThat(cache.search(barrier(1), "a", query, null)).isEmpty();
    verify(redis, times(1)).opsForValue();
    verify(snapshots, times(2)).searchWithMode("gen", 1, "a", query, null, 2);
  }

  private static BarrierSnapshot barrier(long revision) {
    return new BarrierSnapshot(revision, revision, revision, revision, "gen");
  }
}
