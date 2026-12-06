package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.consistency.PublicBarrierGuard;
import com.cognitanexus.query.platform.web.ApiResponse;
import com.cognitanexus.query.platform.web.TraceIdHolder;
import com.cognitanexus.sharedkernel.BusinessException;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(prefix = "cn.query.kuzu", name = "enabled", havingValue = "true")
class KuzuVectorSearchController {

  private final PublicBarrierGuard guard;
  private final KuzuSnapshots snapshots;

  KuzuVectorSearchController(PublicBarrierGuard guard, KuzuSnapshots snapshots) {
    this.guard = guard;
    this.snapshots = snapshots;
  }

  @PostMapping("/internal/v1/maintenance/kuzu/similar")
  public ApiResponse<Page> similar(@RequestBody VectorInput input) {
    if (input == null) {
      throw BusinessException.invalidArgument("必须提交向量检索参数");
    }
    var request =
        new KuzuVectorIndex.Request(
            input.model(), input.embedding(), input.dataNature(), input.limit());
    var barrier = guard.assertPubliclyServed();
    long revision = barrier.publishedRevision();
    var items =
        snapshots.readSession(
            barrier.activeGeneration(),
            revision,
            session ->
                KuzuVectorIndex.search(
                    session.connection(), revision, request, session.capabilities().allReal()));
    return ApiResponse.ok(
        new Page(revision, request.model(), request.dataNature(), items), TraceIdHolder.current());
  }

  @PostMapping("/internal/v1/maintenance/kuzu/vectors/incremental")
  public ApiResponse<IncrementalReceipt> incremental(@RequestBody IncrementalVectorInput input) {
    if (input == null || input.model() == null || input.model().isBlank()) {
      throw BusinessException.invalidArgument("必须提交增量向量模型与更新内容");
    }
    var barrier = guard.assertPubliclyServed();
    long revision = barrier.publishedRevision();
    List<String> deletes = input.deleteIds() == null ? List.of() : input.deleteIds();
    Map<String, List<Float>> upserts = input.upserts() == null ? Map.of() : input.upserts();
    int affected =
        snapshots.updateVectors(
            barrier.activeGeneration(), revision, input.model(), deletes, upserts);
    return ApiResponse.ok(
        new IncrementalReceipt(revision, input.model(), affected), TraceIdHolder.current());
  }

  record VectorInput(String model, List<Float> embedding, String dataNature, Integer limit) {}

  record IncrementalVectorInput(
      String model, List<String> deleteIds, Map<String, List<Float>> upserts) {}

  record IncrementalReceipt(long publishedRevision, String model, int affectedVectors) {}

  record Page(
      long publishedRevision,
      String model,
      String dataNatureScope,
      List<KuzuVectorIndex.Hit> items) {}
}
