package com.cognitanexus.query.kuzu;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

class KuzuDeltaWorker {

  private static final Logger log = LoggerFactory.getLogger(KuzuDeltaWorker.class);
  private final KuzuSnapshots snapshots;
  private final KuzuDeltaReader reader;
  private final KuzuMetrics metrics;
  private String lastFailure;

  KuzuDeltaWorker(KuzuSnapshots snapshots, KuzuDeltaReader reader, KuzuMetrics metrics) {
    this.snapshots = snapshots;
    this.reader = reader;
    this.metrics = metrics;
  }

  @Scheduled(fixedDelayString = "${cn.query.kuzu.incremental-interval-ms:5000}")
  void advance() {
    try {
      var version = snapshots.currentVersion();
      if (version.isPresent()) {
        reader
            .read(version.get())
            .ifPresent(
                batch -> {
                  snapshots.apply(batch);
                  metrics.applied();
                });
      }
      lastFailure = null;
    } catch (RuntimeException ex) {
      if (ex instanceof KuzuDeltaReader.ReplayBlocked) {
        metrics.blocked();
      } else {
        metrics.failed();
      }
      String message =
          ex instanceof KuzuDeltaReader.ReplayBlocked
              ? ex.getMessage()
              : ex.getClass().getSimpleName();
      if (!java.util.Objects.equals(message, lastFailure)) {
        log.warn("Kuzu replay deferred: {}", message);
        lastFailure = message;
      }
    }
  }
}
