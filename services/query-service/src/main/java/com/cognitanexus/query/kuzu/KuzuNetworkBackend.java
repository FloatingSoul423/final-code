package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.consistency.PublicBarrierGuard.BarrierSnapshot;
import com.cognitanexus.query.graph.application.CollaborationGraphService;
import com.cognitanexus.query.graph.domain.GraphFilterCriteria;
import com.cognitanexus.query.graph.domain.GraphPathResult;
import com.cognitanexus.query.network.application.GraphNetworkBackend;
import com.cognitanexus.query.network.application.NetworkGraphQueryService;
import com.cognitanexus.query.network.domain.GraphProjectionStatus;
import com.cognitanexus.query.network.infrastructure.NetworkMapper;
import com.cognitanexus.query.projection.application.ProjectionProperties;
import com.cognitanexus.query.projection.application.ProjectionRepositories.InboxStore;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

public class KuzuNetworkBackend implements GraphNetworkBackend {

  private final KuzuSnapshots snapshots;
  private final ProjectionProperties limits;
  private final NetworkMapper mapper;
  private final InboxStore inbox;
  private final boolean nativeShortestEnabled;

  KuzuNetworkBackend(
      KuzuSnapshots snapshots,
      ProjectionProperties limits,
      NetworkMapper mapper,
      InboxStore inbox) {
    this(snapshots, limits, mapper, inbox, false);
  }

  KuzuNetworkBackend(
      KuzuSnapshots snapshots,
      ProjectionProperties limits,
      NetworkMapper mapper,
      InboxStore inbox,
      boolean nativeShortestEnabled) {
    this.snapshots = snapshots;
    this.limits = limits;
    this.mapper = mapper;
    this.inbox = inbox;
    this.nativeShortestEnabled = nativeShortestEnabled;
  }

  @Override
  public GraphProjectionStatus status(long revision, String generation) {
    if (!snapshots.hasGraphScopes()) {
      return GraphProjectionStatus.schemaNotReady(revision, generation);
    }
    return snapshots
        .currentVersion()
        .filter(
            version -> version.generation().equals(generation) && version.revision() == revision)
        .map(version -> GraphProjectionStatus.ready(revision, revision, generation))
        .orElseGet(
            () ->
                GraphProjectionStatus.metaUnreadable(
                    revision, generation, "Kuzu snapshot revision mismatch"));
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, Object> neighborhood(
      BarrierSnapshot barrier, String id, int depth, int maxNodes, GraphFilterCriteria criteria) {
    return read(barrier, service -> service.neighborhood(barrier, id, depth, maxNodes, criteria));
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, Object> shortestPath(
      BarrierSnapshot barrier, String from, String to, GraphFilterCriteria criteria) {
    if (!nativeShortestEnabled) {
      return read(barrier, service -> service.shortestPath(barrier, from, to, criteria));
    }
    var postgres = inbox.readProgress(limits.consumerId());
    if (postgres.publishedRevision() != barrier.publishedRevision()
        || !postgres.activeGeneration().equals(barrier.activeGeneration())) {
      throw new BusinessException(ErrorCode.VIEW_UPDATING, "合作网络版本已更新，请重试");
    }
    return snapshots.readSession(
        barrier.activeGeneration(),
        barrier.publishedRevision(),
        session -> {
          GraphFilterCriteria effective =
              criteria == null ? GraphFilterCriteria.realOnly() : criteria;
          boolean allReal = session.capabilities().allReal();
          var graphs =
              new CollaborationGraphService(
                  new KuzuCollaborationRepository(
                      session.connection(), barrier.publishedRevision(), allReal),
                  limits.graphMaxNodes(),
                  limits.graphMaxEdges(),
                  limits.graphBudgetMillis());
          var service = new NetworkGraphQueryService(graphs, mapper, limits, this::status);
          Optional<GraphPathResult> nativeResult =
              KuzuNativeShortestPath.tryFind(session.connection(), from, to, effective, allReal);
          return nativeResult
              .map(result -> service.formatShortestPath(barrier, from, to, effective, result))
              .orElseGet(() -> service.shortestPath(barrier, from, to, effective));
        });
  }

  private Map<String, Object> read(
      BarrierSnapshot barrier, Function<NetworkGraphQueryService, Map<String, Object>> query) {
    var postgres = inbox.readProgress(limits.consumerId());
    if (postgres.publishedRevision() != barrier.publishedRevision()
        || !postgres.activeGeneration().equals(barrier.activeGeneration())) {
      throw new BusinessException(ErrorCode.VIEW_UPDATING, "合作网络版本已更新，请重试");
    }
    return snapshots.readSession(
        barrier.activeGeneration(),
        barrier.publishedRevision(),
        session -> {
          var graphs =
              new CollaborationGraphService(
                  new KuzuCollaborationRepository(
                      session.connection(),
                      barrier.publishedRevision(),
                      session.capabilities().allReal()),
                  limits.graphMaxNodes(),
                  limits.graphMaxEdges(),
                  limits.graphBudgetMillis());
          return query.apply(new NetworkGraphQueryService(graphs, mapper, limits, this::status));
        });
  }
}
