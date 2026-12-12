package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.platform.scope.DataNatureScope;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.ladybugdb.Connection;
import com.ladybugdb.PreparedStatement;
import com.ladybugdb.Value;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Kùzu 多跳引用网络 Top-K 查询。
 *
 * <p>保留引用方向（{@code citing -> cited}），仅在当前已发布且公开生效的成果集合上扩展，
 * 按跳严格施加 Top-K 预算，避免超级高被引论文在 2-3 跳展开时拖垮内存与延迟。
 */
final class KuzuCitationIndex {

  static final int MAX_HOPS = 3;
  static final int MAX_TOP_K = 50;

  // Kùzu 0.11 中对关系表使用 OPTIONAL MATCH 会退化为全表 HashJoin（500 万库单次 >1s）；
  // 拆分为按主键点查邻居 ID/年份 + 按主键点查入度（经本地缓存去重）+ 仅对入选 Top-K 节点回查标题，
  // 并按跳收紧每前沿候选上限，避免 2-3 跳高被引论文触发数万次随机读盘。
  private static final int HOP1_MAX_CANDIDATES = 256;
  private static final int DEEP_HOP_MAX_CANDIDATES = 64;

  private static final String ROOT_QUERY =
      """
      MATCH (w:Work {id:$id})
      WHERE $nature = 'ALL' OR w.nature = $nature
      RETURN w.title, w.kind, w.nature, w.publication_year
      """;

  private static final String NODE_META_QUERY =
      "MATCH (w:Work {id:$id}) RETURN w.title, w.kind, w.nature";

  private static final String IN_DEGREE_FILTERED_QUERY =
      """
      MATCH (citer:Work)-[:Cites]->(w:Work {id:$id})
      WHERE citer.nature = $nature
      RETURN count(DISTINCT citer.id)
      """;

  private static final String IN_DEGREE_FAST_QUERY =
      "MATCH (:Work)-[:Cites]->(w:Work {id:$id}) RETURN count(*)";

  private static final String OUTGOING_STEP_FILTERED =
      """
      MATCH (src:Work {id:$id})-[:Cites]->(dst:Work)
      WHERE dst.id <> src.id AND dst.nature = $nature
      RETURN src.id, dst.id, dst.publication_year
      LIMIT $cap
      """;

  private static final String OUTGOING_STEP_UNFILTERED =
      """
      MATCH (src:Work {id:$id})-[:Cites]->(dst:Work)
      WHERE dst.id <> src.id
      RETURN src.id, dst.id, dst.publication_year
      LIMIT $cap
      """;

  private static final String INCOMING_STEP_FILTERED =
      """
      MATCH (citer:Work)-[:Cites]->(target:Work {id:$id})
      WHERE citer.id <> target.id AND citer.nature = $nature
      RETURN citer.id, target.id, citer.publication_year
      LIMIT $cap
      """;

  private static final String INCOMING_STEP_UNFILTERED =
      """
      MATCH (citer:Work)-[:Cites]->(target:Work {id:$id})
      WHERE citer.id <> target.id
      RETURN citer.id, target.id, citer.publication_year
      LIMIT $cap
      """;

  private static final Comparator<StepRow> OUTGOING_ORDER =
      Comparator.comparingLong(StepRow::inDegree)
          .reversed()
          .thenComparing(StepRow::publicationYear, Comparator.nullsLast(Comparator.reverseOrder()))
          .thenComparing(StepRow::toId)
          .thenComparing(StepRow::fromId);

  private static final Comparator<StepRow> INCOMING_ORDER =
      Comparator.comparingLong(StepRow::inDegree)
          .reversed()
          .thenComparing(StepRow::publicationYear, Comparator.nullsLast(Comparator.reverseOrder()))
          .thenComparing(StepRow::fromId)
          .thenComparing(StepRow::toId);

  private KuzuCitationIndex() {}

  static Result query(Connection connection, long revision, Request request) {
    return query(
        connection, revision, request, false, KuzuSnapshotBuilder.hasCitations(connection));
  }

  static Result query(
      Connection connection,
      long revision,
      Request request,
      boolean allReal,
      boolean hasCitations) {
    if (!hasCitations) {
      throw new BusinessException(ErrorCode.VIEW_UPDATING, "当前 Kùzu 快照的引用图尚未发布");
    }
    boolean fastUnfiltered =
        "ALL".equals(request.dataNature()) || (allReal && "REAL".equals(request.dataNature()));
    Map<String, Long> inDegreeCache = new HashMap<>();
    try (var scope = new Value(request.dataNature());
        var inDegreeStmt =
            connection.prepare(fastUnfiltered ? IN_DEGREE_FAST_QUERY : IN_DEGREE_FILTERED_QUERY);
        var nodeMetaStmt = connection.prepare(NODE_META_QUERY)) {
      Node root =
          findRoot(
              connection, inDegreeStmt, scope, fastUnfiltered, request.workId(), inDegreeCache);
      if (root == null) {
        throw BusinessException.notFound("没有可公开的索引成果");
      }

      Map<String, Node> nodes = new LinkedHashMap<>();
      nodes.put(root.id(), root);
      List<Edge> edges = new ArrayList<>();
      Set<String> edgeKeys = new LinkedHashSet<>();
      boolean truncated = false;

      if (request.direction() == Direction.OUTGOING || request.direction() == Direction.BOTH) {
        truncated |=
            expand(
                connection,
                inDegreeStmt,
                nodeMetaStmt,
                scope,
                fastUnfiltered,
                request.workId(),
                request.hops(),
                request.topK(),
                true,
                inDegreeCache,
                nodes,
                edges,
                edgeKeys);
      }
      if (request.direction() == Direction.INCOMING || request.direction() == Direction.BOTH) {
        truncated |=
            expand(
                connection,
                inDegreeStmt,
                nodeMetaStmt,
                scope,
                fastUnfiltered,
                request.workId(),
                request.hops(),
                request.topK(),
                false,
                inDegreeCache,
                nodes,
                edges,
                edgeKeys);
      }

      return new Result(
          request.workId(),
          revision,
          request.direction().name(),
          request.hops(),
          request.topK(),
          request.dataNature(),
          truncated,
          List.copyOf(nodes.values()),
          List.copyOf(edges));
    }
  }

  private static int candidateCapForHop(int hop, int topK) {
    if (hop == 1) {
      return Math.min(HOP1_MAX_CANDIDATES, Math.max(topK * 12, 120));
    }
    return Math.min(DEEP_HOP_MAX_CANDIDATES, Math.max(topK * 3, 24));
  }

  private static boolean expand(
      Connection connection,
      PreparedStatement inDegreeStmt,
      PreparedStatement nodeMetaStmt,
      Value scope,
      boolean fastUnfiltered,
      String rootId,
      int maxHops,
      int topK,
      boolean outgoing,
      Map<String, Long> inDegreeCache,
      Map<String, Node> nodes,
      List<Edge> edges,
      Set<String> edgeKeys) {
    boolean truncated = false;
    Set<String> visited = new LinkedHashSet<>();
    visited.add(rootId);
    List<String> frontier = List.of(rootId);
    String cypher =
        outgoing
            ? (fastUnfiltered ? OUTGOING_STEP_UNFILTERED : OUTGOING_STEP_FILTERED)
            : (fastUnfiltered ? INCOMING_STEP_UNFILTERED : INCOMING_STEP_FILTERED);

    try (var stepStmt = connection.prepare(cypher)) {
      for (int hop = 1; hop <= maxHops && !frontier.isEmpty(); hop++) {
        int frontierCap = candidateCapForHop(hop, topK);
        StepResult step;
        try (var candidateCap = new Value((long) frontierCap)) {
          step =
              runStep(
                  connection,
                  stepStmt,
                  inDegreeStmt,
                  scope,
                  fastUnfiltered,
                  candidateCap,
                  frontierCap,
                  frontier,
                  topK + 1,
                  outgoing,
                  inDegreeCache);
        }
        truncated |= step.truncated();
        List<StepRow> rows = step.rows();
        if (rows.size() > topK) {
          truncated = true;
        }
        List<String> nextFrontier = new ArrayList<>();
        int accepted = 0;
        for (StepRow row : rows) {
          if (accepted >= topK) {
            break;
          }
          String discoveredId = outgoing ? row.toId() : row.fromId();
          String key = row.fromId() + "->" + row.toId();
          if (edgeKeys.add(key)) {
            edges.add(new Edge(row.fromId(), row.toId(), hop, outgoing ? "OUTGOING" : "INCOMING"));
          }
          if (!nodes.containsKey(discoveredId)) {
            NodeMeta meta = lookupNodeMeta(connection, nodeMetaStmt, discoveredId);
            if (meta != null) {
              nodes.put(
                  discoveredId,
                  new Node(
                      discoveredId,
                      meta.title(),
                      meta.kind(),
                      meta.nature(),
                      row.publicationYear(),
                      row.inDegree(),
                      hop));
            }
          }
          if (visited.add(discoveredId)) {
            nextFrontier.add(discoveredId);
          }
          accepted++;
        }
        frontier = nextFrontier;
      }
    }
    return truncated;
  }

  private static StepResult runStep(
      Connection connection,
      PreparedStatement stepStmt,
      PreparedStatement inDegreeStmt,
      Value scope,
      boolean fastUnfiltered,
      Value candidateCap,
      int frontierCap,
      List<String> frontier,
      int limit,
      boolean outgoing,
      Map<String, Long> inDegreeCache) {
    List<StepRow> rows = new ArrayList<>();
    boolean capped = false;
    for (String frontierId : frontier) {
      int countForFrontier = 0;
      try (var idVal = new Value(frontierId);
          var result =
              connection.execute(
                  stepStmt,
                  fastUnfiltered
                      ? Map.of("id", idVal, "cap", candidateCap)
                      : Map.of("id", idVal, "nature", scope, "cap", candidateCap))) {
        KuzuCypher.check(result);
        while (result.hasNext()) {
          countForFrontier++;
          try (var row = result.getNext();
              var fromId = row.getValue(0);
              var toId = row.getValue(1);
              var pubYear = row.getValue(2)) {
            String from = fromId.getValue();
            String to = toId.getValue();
            String targetId = outgoing ? to : from;
            Number yearNum = pubYear.isNull() ? null : pubYear.getValue();
            long inDegree =
                queryInDegree(
                    connection, inDegreeStmt, scope, fastUnfiltered, targetId, inDegreeCache);
            rows.add(new StepRow(from, to, yearNum == null ? null : yearNum.intValue(), inDegree));
          }
        }
      }
      if (countForFrontier >= frontierCap) {
        capped = true;
      }
    }
    if (rows.size() > 1) {
      rows.sort(outgoing ? OUTGOING_ORDER : INCOMING_ORDER);
    }
    if (rows.size() > limit) {
      return new StepResult(new ArrayList<>(rows.subList(0, limit)), true);
    }
    return new StepResult(rows, capped);
  }

  private static NodeMeta lookupNodeMeta(
      Connection connection, PreparedStatement nodeMetaStmt, String workId) {
    try (var idVal = new Value(workId);
        var result = connection.execute(nodeMetaStmt, Map.of("id", idVal))) {
      KuzuCypher.check(result);
      if (!result.hasNext()) {
        return null;
      }
      try (var row = result.getNext();
          var title = row.getValue(0);
          var kind = row.getValue(1);
          var nature = row.getValue(2)) {
        return new NodeMeta(title.getValue(), kind.getValue(), nature.getValue());
      }
    }
  }

  private static long queryInDegree(
      Connection connection,
      PreparedStatement inDegreeStmt,
      Value scope,
      boolean fastUnfiltered,
      String workId,
      Map<String, Long> cache) {
    Long cached = cache.get(workId);
    if (cached != null) {
      return cached;
    }
    long degree = 0L;
    try (var idVal = new Value(workId);
        var result =
            connection.execute(
                inDegreeStmt,
                fastUnfiltered ? Map.of("id", idVal) : Map.of("id", idVal, "nature", scope))) {
      KuzuCypher.check(result);
      if (result.hasNext()) {
        try (var row = result.getNext();
            var val = row.getValue(0)) {
          Number degNum = val.getValue();
          degree = degNum == null ? 0L : degNum.longValue();
        }
      }
    }
    cache.put(workId, degree);
    return degree;
  }

  private static Node findRoot(
      Connection connection,
      PreparedStatement inDegreeStmt,
      Value scope,
      boolean fastUnfiltered,
      String workId,
      Map<String, Long> inDegreeCache) {
    try (var id = new Value(workId);
        var statement = connection.prepare(ROOT_QUERY);
        var result = connection.execute(statement, Map.of("id", id, "nature", scope))) {
      KuzuCypher.check(result);
      if (!result.hasNext()) {
        return null;
      }
      try (var row = result.getNext();
          var title = row.getValue(0);
          var kind = row.getValue(1);
          var rowNature = row.getValue(2);
          var pubYear = row.getValue(3)) {
        Number yearNum = pubYear.isNull() ? null : pubYear.getValue();
        long inDegree =
            queryInDegree(connection, inDegreeStmt, scope, fastUnfiltered, workId, inDegreeCache);
        return new Node(
            workId,
            title.getValue(),
            kind.getValue(),
            rowNature.getValue(),
            yearNum == null ? null : yearNum.intValue(),
            inDegree,
            0);
      }
    }
  }

  private record NodeMeta(String title, String kind, String nature) {}

  private record StepResult(List<StepRow> rows, boolean truncated) {}

  enum Direction {
    OUTGOING,
    INCOMING,
    BOTH;

    static Direction parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return BOTH;
      }
      try {
        return Direction.valueOf(raw.strip().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException ex) {
        throw BusinessException.invalidArgument("引用方向仅支持 OUTGOING / INCOMING / BOTH");
      }
    }
  }

  record Request(String workId, Direction direction, int hops, int topK, String dataNature) {
    Request {
      if (workId == null || workId.isBlank() || workId.length() > 160) {
        throw BusinessException.invalidArgument("成果 ID 无效");
      }
      if (hops < 1 || hops > MAX_HOPS) {
        throw BusinessException.invalidArgument("引用跳数必须在 1 到 " + MAX_HOPS + " 之间");
      }
      if (topK < 1 || topK > MAX_TOP_K) {
        throw BusinessException.invalidArgument("每跳 Top-K 必须在 1 到 " + MAX_TOP_K + " 之间");
      }
      workId = workId.strip();
      direction = direction == null ? Direction.BOTH : direction;
      dataNature = DataNatureScope.label(DataNatureScope.normalize(dataNature));
    }
  }

  record Node(
      String id,
      String title,
      String type,
      String dataNature,
      Integer publicationYear,
      long inSiteCitedCount,
      int hop) {}

  record Edge(String citingId, String citedId, int hop, String direction) {}

  record Result(
      String rootId,
      long publishedRevision,
      String direction,
      int hops,
      int topK,
      String dataNatureScope,
      boolean truncated,
      List<Node> nodes,
      List<Edge> edges) {}

  private record StepRow(String fromId, String toId, Integer publicationYear, long inDegree) {}
}
