package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.consistency.PublicBarrierGuard;
import com.cognitanexus.query.network.infrastructure.NetworkMapper;
import com.cognitanexus.query.projection.application.ProjectionProperties;
import com.cognitanexus.query.projection.application.ProjectionRepositories.InboxStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "cn.query.kuzu", name = "enabled", havingValue = "true")
class KuzuConfiguration {

  @Bean(destroyMethod = "close")
  KuzuSnapshots kuzuSnapshots(
      @Value("${cn.query.kuzu.snapshot-root}") Path snapshotRoot,
      @Value("${cn.query.kuzu.buffer-mib}") long bufferMiB,
      @Value("${cn.query.kuzu.query-timeout-ms}") long timeoutMillis,
      @Value("${cn.query.kuzu.max-concurrent-searches}") int maxConcurrentSearches,
      @Value("${cn.query.kuzu.incremental-enabled:false}") boolean incremental,
      @Value("${cn.query.kuzu.query-threads:0}") int queryThreads,
      @Value("${cn.query.kuzu.search-acquire-timeout-ms:2500}") long acquireTimeoutMillis,
      @Value("${cn.query.kuzu.lucene-enabled:false}") boolean luceneEnabled) {
    if (bufferMiB <= 0
        || timeoutMillis <= 0
        || maxConcurrentSearches <= 0
        || queryThreads < 0
        || acquireTimeoutMillis < 0) {
      throw new IllegalArgumentException(
          "Kuzu buffer, timeout and concurrency must be positive; threads and acquire timeout non-negative");
    }
    int resolvedThreads = queryThreads == 0 ? KuzuSnapshots.DEFAULT_QUERY_THREADS : queryThreads;
    return new KuzuSnapshots(
        snapshotRoot,
        Math.multiplyExact(bufferMiB, 1024L * 1024L),
        timeoutMillis,
        maxConcurrentSearches,
        incremental,
        resolvedThreads,
        acquireTimeoutMillis,
        luceneEnabled);
  }

  @Bean
  KuzuSearchCache kuzuSearchCache(
      KuzuSnapshots snapshots,
      ObjectMapper json,
      StringRedisTemplate redis,
      @Value("${cn.query.kuzu.cache-local-entries:256}") int localEntries,
      @Value("${cn.query.kuzu.cache-ttl:20s}") Duration ttl,
      @Value("${cn.query.kuzu.cache-redis-enabled:false}") boolean redisEnabled) {
    if (localEntries < 0
        || localEntries > 4096
        || ttl.isZero()
        || ttl.isNegative()
        || ttl.compareTo(Duration.ofMinutes(5)) > 0) {
      throw new IllegalArgumentException("Invalid Kuzu search cache budget");
    }
    return new KuzuSearchCache(snapshots, json, redisEnabled ? redis : null, localEntries, ttl);
  }

  @Bean
  KuzuMetrics kuzuMetrics(MeterRegistry registry, KuzuSnapshots snapshots) {
    return new KuzuMetrics(registry, snapshots);
  }

  @Bean
  KuzuSearchPageService kuzuSearchPageService(
      PublicBarrierGuard guard,
      KuzuSnapshots snapshots,
      KuzuSearchCache cache,
      ObjectMapper json,
      KuzuMetrics metrics) {
    return new KuzuSearchPageService(guard, snapshots, cache, json, metrics);
  }

  @Bean
  KuzuWorkLookup kuzuWorkLookup(
      PublicBarrierGuard guard,
      KuzuSnapshots snapshots,
      StringRedisTemplate redis,
      @Value("${cn.query.kuzu.id-bloom-enabled:false}") boolean bloomEnabled) {
    return new KuzuWorkLookup(guard, snapshots, new KuzuIdBloom(bloomEnabled ? redis : null));
  }

  @Bean
  KuzuSemanticSearchService kuzuSemanticSearchService(
      PublicBarrierGuard guard,
      KuzuSnapshots snapshots,
      ObjectMapper json,
      @Value("${cn.query.kuzu.embedding.enabled:false}") boolean enabled,
      @Value("${cn.query.kuzu.embedding.base-url:http://127.0.0.1:8092}") String baseUrl,
      @Value("${cn.query.kuzu.embedding.model:BAAI/bge-small-en-v1.5}") String model,
      @Value("${cn.query.kuzu.embedding.timeout-ms:8000}") long timeoutMs) {
    return new KuzuSemanticSearchService(
        guard, snapshots, json, enabled, baseUrl, model, timeoutMs);
  }

  @Bean
  KuzuNetworkBackend kuzuNetworkBackend(
      KuzuSnapshots snapshots,
      ProjectionProperties limits,
      NetworkMapper mapper,
      InboxStore inbox,
      @Value("${cn.query.kuzu.native-shortest-enabled:false}") boolean nativeShortestEnabled) {
    return new KuzuNetworkBackend(snapshots, limits, mapper, inbox, nativeShortestEnabled);
  }

  @Configuration(proxyBeanMethods = false)
  @ConditionalOnProperty(
      prefix = "cn.query.kuzu",
      name = {"enabled", "incremental-enabled"},
      havingValue = "true")
  static class IncrementalConfiguration {

    @Bean
    KuzuChangeCapture kuzuChangeCapture(JdbcTemplate jdbc) {
      return new KuzuChangeCapture(jdbc);
    }

    @Bean
    KuzuDeltaReader kuzuDeltaReader(
        InboxStore inbox,
        NamedParameterJdbcTemplate jdbc,
        ProjectionProperties projection,
        KuzuMetrics metrics,
        @Value("${cn.query.kuzu.incremental-max-revisions:10000}") int maxRevisions,
        @Value("${cn.query.kuzu.incremental-max-works:2000}") int maxWorks,
        @Value("${cn.query.kuzu.incremental-max-authorships:100000}") int maxAuthorships) {
      if (maxRevisions < 1
          || maxWorks < 1
          || maxWorks > 10000
          || maxAuthorships < 1
          || maxAuthorships > 1000000) {
        throw new IllegalArgumentException("Invalid Kuzu replay budget");
      }
      return new KuzuDeltaReader(
          inbox, jdbc, projection.consumerId(), maxRevisions, maxWorks, maxAuthorships, metrics);
    }

    @Bean
    KuzuDeltaWorker kuzuDeltaWorker(
        KuzuSnapshots snapshots, KuzuDeltaReader reader, KuzuMetrics metrics) {
      return new KuzuDeltaWorker(snapshots, reader, metrics);
    }
  }
}
