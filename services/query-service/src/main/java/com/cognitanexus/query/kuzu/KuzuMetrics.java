package com.cognitanexus.query.kuzu;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

class KuzuMetrics {

  private final Counter applied;
  private final Counter blocked;
  private final Counter errors;
  private final Timer searchLatency;
  private final AtomicLong published = new AtomicLong(-1);

  KuzuMetrics(MeterRegistry registry, KuzuSnapshots snapshots) {
    registry.gauge(
        "cn.kuzu.projection.revision",
        snapshots,
        store -> store.currentVersion().map(KuzuSnapshotBuilder.Version::revision).orElse(-1L));
    registry.gauge("cn.kuzu.source.revision", published);
    applied = registry.counter("cn.kuzu.replay", "outcome", "applied");
    blocked = registry.counter("cn.kuzu.replay", "outcome", "blocked");
    errors = registry.counter("cn.kuzu.replay", "outcome", "error");
    searchLatency =
        Timer.builder("cn.kuzu.search.duration").publishPercentileHistogram().register(registry);
  }

  void applied() {
    applied.increment();
  }

  void observePublished(long revision) {
    published.set(revision);
  }

  void blocked() {
    blocked.increment();
  }

  void failed() {
    errors.increment();
  }

  void recordSearch(long elapsedNanos) {
    searchLatency.record(elapsedNanos, TimeUnit.NANOSECONDS);
  }
}
