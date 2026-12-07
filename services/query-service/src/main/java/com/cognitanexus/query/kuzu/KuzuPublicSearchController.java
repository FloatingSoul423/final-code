package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.consistency.PublicBarrierGuard;
import com.cognitanexus.query.platform.scope.DataNatureScope;
import com.cognitanexus.query.platform.web.ApiResponse;
import com.cognitanexus.query.platform.web.TraceIdHolder;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(
    prefix = "cn.query.kuzu",
    name = {"enabled", "public-search-enabled"},
    havingValue = "true")
@RequestMapping("/api/v1/public/search")
class KuzuPublicSearchController {

  private static final int MAX_ANALYTICS_CACHE_ENTRIES = 64;

  private final KuzuSearchPageService service;
  private final KuzuWorkLookup lookup;
  private final KuzuSemanticSearchService semantic;
  private final PublicBarrierGuard guard;
  private final KuzuSnapshots snapshots;
  private final ConcurrentHashMap<String, KuzuAnalyticsQuery.Overview> overviewCache =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, KuzuAnalyticsQuery.Facets> facetsCache =
      new ConcurrentHashMap<>();

  KuzuPublicSearchController(
      KuzuSearchPageService service,
      KuzuWorkLookup lookup,
      KuzuSemanticSearchService semantic,
      PublicBarrierGuard guard,
      KuzuSnapshots snapshots) {
    this.service = service;
    this.lookup = lookup;
    this.semantic = semantic;
    this.guard = guard;
    this.snapshots = snapshots;
  }

  @GetMapping("/indexed-achievements")
  public ApiResponse<KuzuSearchPageService.Page> achievements(
      @RequestParam("q") String keyword,
      @RequestParam(required = false) String dataNature,
      @RequestParam(required = false) String type,
      @RequestParam(required = false) String topic,
      @RequestParam(required = false) String organization,
      @RequestParam(required = false) Integer yearFrom,
      @RequestParam(required = false) Integer yearTo,
      @RequestParam(defaultValue = "20") int limit,
      @RequestParam(required = false) String cursor) {
    var query =
        new KuzuSearchQuery(
            keyword, dataNature, type, topic, organization, yearFrom, yearTo, limit);
    return ApiResponse.ok(service.search(query, cursor), TraceIdHolder.current());
  }

  @GetMapping("/indexed-achievements/{id}")
  public ApiResponse<KuzuWorkLookup.Work> achievement(
      @PathVariable String id, @RequestParam(required = false) String dataNature) {
    return ApiResponse.ok(lookup.find(id, dataNature), TraceIdHolder.current());
  }

  @GetMapping("/indexed-achievements/{id}/citations")
  public ApiResponse<KuzuCitationIndex.Result> citations(
      @PathVariable String id,
      @RequestParam(defaultValue = "BOTH") String direction,
      @RequestParam(defaultValue = "2") int hops,
      @RequestParam(defaultValue = "10") int topK,
      @RequestParam(required = false) String dataNature) {
    var request =
        new KuzuCitationIndex.Request(
            id, KuzuCitationIndex.Direction.parse(direction), hops, topK, dataNature);
    var barrier = guard.assertPubliclyServed();
    long revision = barrier.publishedRevision();
    var result =
        snapshots.readSession(
            barrier.activeGeneration(),
            revision,
            session ->
                KuzuCitationIndex.query(
                    session.connection(),
                    revision,
                    request,
                    session.capabilities().allReal(),
                    session.capabilities().citations()));
    return ApiResponse.ok(result, TraceIdHolder.current());
  }

  @GetMapping("/indexed-facets")
  public ApiResponse<KuzuAnalyticsQuery.Facets> facets(
      @RequestParam(required = false) String dataNature,
      @RequestParam(defaultValue = "50") int limit) {
    var barrier = guard.assertPubliclyServed();
    String generation = barrier.activeGeneration();
    long revision = barrier.publishedRevision();
    String snapshotId = snapshots.snapshotId(generation, revision);
    String nature = DataNatureScope.label(DataNatureScope.normalize(dataNature));
    String key = snapshotId + ":" + revision + ":" + nature + ":" + limit;
    KuzuAnalyticsQuery.Facets cached = facetsCache.get(key);
    if (cached != null) {
      return ApiResponse.ok(cached, TraceIdHolder.current());
    }
    var result =
        snapshots.readSession(
            generation,
            revision,
            snapshotId,
            session ->
                KuzuAnalyticsQuery.facets(
                    session.connection(),
                    generation,
                    revision,
                    nature,
                    limit,
                    session.capabilities()));
    if (facetsCache.size() >= MAX_ANALYTICS_CACHE_ENTRIES) {
      facetsCache.clear();
    }
    facetsCache.put(key, result);
    return ApiResponse.ok(result, TraceIdHolder.current());
  }

  @GetMapping("/indexed-overview")
  public ApiResponse<KuzuAnalyticsQuery.Overview> overview(
      @RequestParam(required = false) String dataNature) {
    var barrier = guard.assertPubliclyServed();
    String generation = barrier.activeGeneration();
    long revision = barrier.publishedRevision();
    String snapshotId = snapshots.snapshotId(generation, revision);
    String nature = DataNatureScope.label(DataNatureScope.normalize(dataNature));
    String key = snapshotId + ":" + revision + ":" + nature;
    KuzuAnalyticsQuery.Overview cached = overviewCache.get(key);
    if (cached != null) {
      return ApiResponse.ok(cached, TraceIdHolder.current());
    }
    var result =
        snapshots.readSession(
            generation,
            revision,
            snapshotId,
            session ->
                KuzuAnalyticsQuery.overview(
                    session.connection(),
                    generation,
                    revision,
                    nature,
                    session.capabilities(),
                    session.readOnly()));
    if (overviewCache.size() >= MAX_ANALYTICS_CACHE_ENTRIES) {
      overviewCache.clear();
    }
    overviewCache.put(key, result);
    return ApiResponse.ok(result, TraceIdHolder.current());
  }

  @GetMapping("/indexed-semantic/status")
  public ApiResponse<KuzuSemanticSearchService.Status> semanticStatus() {
    return ApiResponse.ok(semantic.status(), TraceIdHolder.current());
  }

  @GetMapping("/indexed-semantic")
  public ApiResponse<KuzuSemanticSearchService.Page> semanticSearch(
      @RequestParam("q") String query,
      @RequestParam(required = false) String dataNature,
      @RequestParam(defaultValue = "20") int limit) {
    return ApiResponse.ok(semantic.search(query, dataNature, limit), TraceIdHolder.current());
  }
}
