package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.graph.domain.GraphCollaborationEdge;
import com.cognitanexus.query.graph.domain.GraphFilterCriteria;
import com.cognitanexus.query.graph.domain.GraphPathResult;
import com.cognitanexus.query.graph.domain.GraphWorkEvidence;
import com.cognitanexus.query.network.domain.NetworkRules;
import com.ladybugdb.Connection;
import com.ladybugdb.LbugList;
import com.ladybugdb.Value;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 基于 Kùzu 原生 {@code ALL SHORTEST} 递归路径的论文合作最短路径加速。
 *
 * <p>仅在结果路径条数未触发截断时直接返回并按字典序裁决并列最短路径、补齐逐跳最小论文 ID 证据；
 * 当并列路径超出预算或条件触发复杂过滤回退时返回 {@link Optional#empty()}，由既有有界双向 BFS 兜底，
 * 确保超限、并列、筛选与证据语义与既有测试完全一致（ADR-006）。
 */
final class KuzuNativeShortestPath {

  private static final Logger log = LoggerFactory.getLogger(KuzuNativeShortestPath.class);

  static final int MAX_CANDIDATE_PATHS = 256;

  private static final String ALL_SHORTEST_CANDIDATES =
      """
      MATCH p = (a:Scholar {id:$from})-[:Authored* ALL SHORTEST 1..12]-(b:Scholar {id:$to})
      RETURN properties(nodes(p), 'id') AS pathIds
      LIMIT $limit
      """;

  private static final String WORK_PROOF_BY_ID =
      "MATCH (proof:Work {id:$id}) RETURN proof.id, proof.title, proof.nature";

  private KuzuNativeShortestPath() {}

  static Optional<GraphPathResult> tryFind(
      Connection connection, String from, String to, GraphFilterCriteria criteria) {
    return tryFind(connection, from, to, criteria, false);
  }

  static Optional<GraphPathResult> tryFind(
      Connection connection,
      String from,
      String to,
      GraphFilterCriteria criteria,
      boolean allReal) {
    if (from == null || to == null || from.isBlank() || to.isBlank() || from.equals(to)) {
      return Optional.empty();
    }
    GraphFilterCriteria effective = criteria == null ? GraphFilterCriteria.realOnly() : criteria;
    // 无额外主题/机构过滤且数据口径为 ALL 时，二部图上每条 Authored 边均有效（假设仅写入合格 PAPER）；
    // 但为防 Work 中存在非 PAPER 或其他 dataNature 节点构成“非法捷径”，只有所有候选最短路径在校验后
    // 至少存在一条全跳均符合条件的路径时才采用原生结果；否则返回 empty 交给带过滤的 BFS 找更长合法路径。
    List<List<String>> candidateScholarPaths = queryShortestScholarPaths(connection, from, to);
    if (candidateScholarPaths == null) {
      return Optional.empty();
    }
    if (candidateScholarPaths.isEmpty()) {
      // 全图（无过滤）下 6 跳内都不可达，则任何更严格过滤下也必然不可达。
      return Optional.of(
          GraphPathResult.unreachable(
              "在 "
                  + NetworkRules.MAX_PATH_DEPTH
                  + " 跳范围内未找到合作路径；这不等于全图不连通，只说明最短距离超过 "
                  + NetworkRules.MAX_PATH_DEPTH
                  + " 跳。起点或终点若在范围内没有合格合作边，也会得到这个结果。",
              2,
              0));
    }

    candidateScholarPaths.sort(KuzuNativeShortestPath::comparePathLexicographically);
    try {
      for (List<String> scholarPath : candidateScholarPaths) {
        List<GraphCollaborationEdge> hopEdges =
            resolveHopEdges(connection, scholarPath, effective, allReal);
        if (hopEdges != null) {
          int hops = scholarPath.size() - 1;
          return Optional.of(
              new GraphPathResult(
                  true,
                  hops,
                  List.copyOf(scholarPath),
                  List.copyOf(hopEdges),
                  scholarPath.size(),
                  hopEdges.size(),
                  "Kùzu 原生 ALL SHORTEST 匹配至第 "
                      + hops
                      + " 跳并校验逐跳公开证据；"
                      + GraphPathResult.PATH_RULE));
        }
      }
    } catch (RuntimeException ex) {
      log.warn(
          "Kuzu native hop evidence lookup failed, falling back to bounded BFS: {}",
          ex.getMessage());
      return Optional.empty();
    }
    // 无过滤最短路径均被过滤条件排除：合法路径可能比无过滤最短路径更长，回退到带过滤的有界 BFS。
    return Optional.empty();
  }

  private static List<List<String>> queryShortestScholarPaths(
      Connection connection, String from, String to) {
    try (var fromVal = new Value(from);
        var toVal = new Value(to);
        var limitVal = new Value((long) MAX_CANDIDATE_PATHS + 1);
        var statement = connection.prepare(ALL_SHORTEST_CANDIDATES);
        var result =
            connection.execute(
                statement, Map.of("from", fromVal, "to", toVal, "limit", limitVal))) {
      KuzuCypher.check(result);
      List<List<String>> scholarPaths = new ArrayList<>();
      int seen = 0;
      while (result.hasNext()) {
        seen++;
        if (seen > MAX_CANDIDATE_PATHS) {
          return null;
        }
        try (var row = result.getNext();
            var idsVal = row.getValue(0)) {
          List<String> nodeIds = extractStringList(idsVal);
          if (nodeIds.isEmpty() || nodeIds.size() % 2 == 0) {
            continue;
          }
          // Kùzu 0.11 的 nodes(p) 仅返回递归路径中间节点：[work1, scholar2, work2, ...]，
          // 不包含起点 a 与终点 b；同时兼容包含端点的情况。
          List<String> scholars = new ArrayList<>();
          if (nodeIds.size() >= 3
              && from.equals(nodeIds.getFirst())
              && to.equals(nodeIds.getLast())) {
            for (int i = 0; i < nodeIds.size(); i += 2) {
              scholars.add(nodeIds.get(i));
            }
          } else {
            scholars.add(from);
            for (int i = 1; i < nodeIds.size(); i += 2) {
              scholars.add(nodeIds.get(i));
            }
            scholars.add(to);
          }
          if (scholars.size() - 1 <= NetworkRules.MAX_PATH_DEPTH) {
            scholarPaths.add(scholars);
          }
        }
      }
      return scholarPaths;
    } catch (RuntimeException ex) {
      log.warn(
          "Kuzu native SHORTEST query failed, falling back to bounded BFS: {}", ex.getMessage());
      return null;
    }
  }

  private static List<String> extractStringList(Value listValue) {
    LbugList list = new LbugList(listValue);
    long size = list.getListSize();
    List<String> items = new ArrayList<>((int) size);
    for (long i = 0; i < size; i++) {
      try (var element = list.getListElement(i)) {
        items.add(element.getValue());
      }
    }
    return items;
  }

  private static List<GraphCollaborationEdge> resolveHopEdges(
      Connection connection,
      List<String> scholarPath,
      GraphFilterCriteria criteria,
      boolean allReal) {
    List<GraphCollaborationEdge> edges = new ArrayList<>(scholarPath.size() - 1);
    for (int i = 0; i < scholarPath.size() - 1; i++) {
      String a = scholarPath.get(i);
      String b = scholarPath.get(i + 1);
      String left = a.compareTo(b) < 0 ? a : b;
      String right = a.compareTo(b) < 0 ? b : a;
      GraphCollaborationEdge edge = queryHopEdge(connection, left, right, criteria, allReal);
      if (edge == null) {
        return null;
      }
      edges.add(edge);
    }
    return edges;
  }

  private static GraphCollaborationEdge queryHopEdge(
      Connection connection,
      String left,
      String right,
      GraphFilterCriteria criteria,
      boolean allReal) {
    // Kùzu 0.11 无法将 WITH 后的动态变量下推为 PRIMARY_KEY_SCAN，
    // 在 1 亿成果库上会退化为全表扫描（>100s / OOM）。
    // 拆分为「按双端主键求最小共著论文 ID」+「按参数化主键点查论文标题与口径」两步，并仅按需读取过滤列。
    String natureLabel = criteria.dataNatureLabel();
    boolean filterNature = !"ALL".equals(natureLabel) && !(allReal && "REAL".equals(natureLabel));
    String topicId = criteria.topicId();
    boolean filterTopic = topicId != null && !topicId.isBlank();
    String orgId = criteria.organization();
    boolean filterOrg = orgId != null && !orgId.isBlank();

    StringBuilder cypher =
        new StringBuilder(
            """
            MATCH (a:Scholar {id:$left})-[:Authored]->(w:Work)<-[:Authored]-(b:Scholar {id:$right})
            WHERE w.kind = 'PAPER'
            """);
    if (filterNature) {
      cypher.append("  AND w.nature = $nature\n");
    }
    if (filterTopic) {
      cypher.append("  AND $topic IN w.topic_ids\n");
    }
    if (filterOrg) {
      cypher.append("  AND $organization IN w.organizations\n");
    }
    cypher.append("RETURN count(DISTINCT w.id) AS strength, min(w.id) AS evidence\n");

    long strength;
    String evidenceId;
    Map<String, Value> params = new java.util.HashMap<>();
    try {
      params.put("left", new Value(left));
      params.put("right", new Value(right));
      if (filterNature) {
        params.put("nature", new Value(natureLabel));
      }
      if (filterTopic) {
        params.put("topic", new Value(topicId));
      }
      if (filterOrg) {
        params.put("organization", new Value(orgId));
      }
      try (var statement = connection.prepare(cypher.toString());
          var result = connection.execute(statement, params)) {
        KuzuCypher.check(result);
        if (!result.hasNext()) {
          return null;
        }
        try (var row = result.getNext();
            var strengthVal = row.getValue(0);
            var evidenceVal = row.getValue(1)) {
          Number count = strengthVal.getValue();
          strength = count == null ? 0L : count.longValue();
          if (strength <= 0L || evidenceVal.isNull()) {
            return null;
          }
          evidenceId = evidenceVal.getValue();
        }
      }
    } finally {
      params.values().forEach(Value::close);
    }

    GraphWorkEvidence proof = lookupWorkProof(connection, evidenceId);
    if (proof == null) {
      return null;
    }
    return new GraphCollaborationEdge(left, right, strength, List.of(proof));
  }

  private static GraphWorkEvidence lookupWorkProof(Connection connection, String workId) {
    try (var idVal = new Value(workId);
        var statement = connection.prepare(WORK_PROOF_BY_ID);
        var result = connection.execute(statement, Map.of("id", idVal))) {
      KuzuCypher.check(result);
      if (!result.hasNext()) {
        return null;
      }
      try (var row = result.getNext();
          var id = row.getValue(0);
          var title = row.getValue(1);
          var origin = row.getValue(2)) {
        return new GraphWorkEvidence(id.getValue(), title.getValue(), origin.getValue());
      }
    }
  }

  private static int comparePathLexicographically(List<String> first, List<String> second) {
    int cmp = Integer.compare(first.size(), second.size());
    if (cmp != 0) {
      return cmp;
    }
    for (int i = 0; i < first.size(); i++) {
      cmp = Comparator.<String>naturalOrder().compare(first.get(i), second.get(i));
      if (cmp != 0) {
        return cmp;
      }
    }
    return 0;
  }
}
