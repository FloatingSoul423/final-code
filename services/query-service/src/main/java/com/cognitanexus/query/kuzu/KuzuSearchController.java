package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.consistency.PublicBarrierGuard;
import com.cognitanexus.query.platform.web.ApiResponse;
import com.cognitanexus.query.platform.web.TraceIdHolder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(prefix = "cn.query.kuzu", name = "enabled", havingValue = "true")
@RequestMapping("/internal/v1/maintenance/kuzu")
class KuzuSearchController {

  private final KuzuSearchPageService service;
  private final PublicBarrierGuard guard;
  private final KuzuSnapshots snapshots;

  KuzuSearchController(
      KuzuSearchPageService service, PublicBarrierGuard guard, KuzuSnapshots snapshots) {
    this.service = service;
    this.guard = guard;
    this.snapshots = snapshots;
  }

  @GetMapping("/search")
  public ApiResponse<KuzuSearchPageService.Page> search(
      @RequestParam("q") String keyword,
      @RequestParam(value = "dataNature", required = false) String dataNature,
      @RequestParam(value = "limit", defaultValue = "20") int limit,
      @RequestParam(required = false) String cursor) {
    var query = new KuzuSearchQuery(keyword, dataNature, null, null, null, limit);
    return ApiResponse.ok(service.search(query, cursor), TraceIdHolder.current());
  }

  @GetMapping("/citations/{id}")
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
}
