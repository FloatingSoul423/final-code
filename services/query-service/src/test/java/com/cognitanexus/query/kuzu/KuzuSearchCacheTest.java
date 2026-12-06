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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

  @Test
  void singleflightCoalescesConcurrentColdMisses() throws Exception {
    var snapshots = mock(KuzuSnapshots.class);
    var cache =
        new KuzuSearchCache(snapshots, new ObjectMapper(), null, 16, Duration.ofSeconds(20));
    var query = new KuzuSearchQuery("quantum", "REAL", null, null, null, 1);
    var hit = new Hit("w1", 2.5, "Quantum", "PAPER", "REAL");
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var calls = new AtomicInteger();
    when(snapshots.searchWithMode("gen", 1, "a", query, null, 2))
        .thenAnswer(
            inv -> {
              calls.incrementAndGet();
              entered.countDown();
              assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
              return new KuzuSnapshots.SearchHits(List.of(hit), false);
            });

    int threads = 32;
    var ready = new CountDownLatch(threads);
    var go = new CountDownLatch(1);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<List<Hit>>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  go.await(5, TimeUnit.SECONDS);
                  return cache.search(barrier(1), "a", query, null);
                }));
      }
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      go.countDown();
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      Thread.sleep(30);
      release.countDown();
      for (var f : futures) {
        assertThat(f.get(5, TimeUnit.SECONDS)).containsExactly(hit);
      }
    }

    assertThat(calls.get()).isEqualTo(1);
    assertThat(cache.stats().backendLoads()).isEqualTo(1);
    assertThat(cache.stats().singleflightCoalesced() + cache.stats().localHits())
        .isEqualTo(threads - 1);
  }

  private static BarrierSnapshot barrier(long revision) {
    return new BarrierSnapshot(revision, revision, revision, revision, "gen");
  }
}
