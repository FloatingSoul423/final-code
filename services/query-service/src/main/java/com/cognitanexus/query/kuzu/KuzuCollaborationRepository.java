package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.graph.application.CollaborationGraphRepository;
import com.cognitanexus.query.graph.domain.GraphCollaborationEdge;
import com.cognitanexus.query.graph.domain.GraphFilterCriteria;
import com.cognitanexus.query.graph.domain.GraphScholarNode;
import com.cognitanexus.query.graph.domain.GraphWorkEvidence;
import com.ladybugdb.Connection;
import com.ladybugdb.PreparedStatement;
import com.ladybugdb.Value;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 按当前前沿从论文二部图展开合作边，固定取最小论文 ID 作为证据。
 *
 * <p>Kùzu 0.11 对 {@code WHERE a.id IN $frontier} 以及 {@code WITH} 后的动态
 * {@code MATCH (proof:Work {id: evidence})} 均会退化为全表扫描（千万至亿级节点耗时数十至上百秒），
 * 因此改为逐节点主键点查展开邻居 + 参数化主键点查证据论文（本地缓存去重），确保在大图上毫秒级展开。
 */
final class KuzuCollaborationRepository implements CollaborationGraphRepository {

  private static final String PROOF_LOOKUP =
      "MATCH (proof:Work {id:$id}) RETURN proof.id, proof.title, proof.nature";

  private static final String FIND_ONE = "MATCH (s:Scholar {id:$id}) RETURN s.id";

  private final Connection connection;
  private final long revision;
  private final boolean allReal;

  KuzuCollaborationRepository(Connection connection, long revision) {
    this(connection, revision, false);
  }

  KuzuCollaborationRepository(Connection connection, long revision, boolean allReal) {
    this.connection = connection;
    this.revision = revision;
    this.allReal = allReal;
  }

  @Override
  public Expansion expand(Collection<String> frontier, GraphFilterCriteria criteria, int maxEdges) {
    if (frontier.isEmpty()) {
      return Expansion.empty();
    }
    if (maxEdges <= 0) {
      return new Expansion(List.of(), true);
    }
    String natureLabel = criteria.dataNatureLabel();
    boolean filterNature = !"ALL".equals(natureLabel) && !(allReal && "REAL".equals(natureLabel));
    String topicId = criteria.topicId();
    boolean filterTopic = topicId != null && !topicId.isBlank();
    String orgId = criteria.organization();
    boolean filterOrg = orgId != null && !orgId.isBlank();

    StringBuilder expandCypher =
        new StringBuilder(
            """
            MATCH (a:Scholar {id:$seed})-[:Authored]->(w:Work)<-[:Authored]-(b:Scholar)
            WHERE b.id <> $seed AND w.kind = 'PAPER'
            """);
    if (filterNature) {
      expandCypher.append("  AND w.nature = $nature\n");
    }
    if (filterTopic) {
      expandCypher.append("  AND $topic IN w.topic_ids\n");
    }
    if (filterOrg) {
      expandCypher.append("  AND $organization IN w.organizations\n");
    }
    expandCypher.append(
        """
        WITH DISTINCT b.id AS peerId, w.id AS workId
        RETURN peerId, count(*) AS strength, min(workId) AS evidence
        ORDER BY peerId LIMIT $limit
        """);

    TreeSet<String> sortedFrontier = new TreeSet<>(frontier);
    TreeMap<EdgeKey, RawEdge> collected = new TreeMap<>();
    boolean truncated = false;
    Map<String, Value> sharedParams = new HashMap<>();
    try {
      if (filterNature) {
        sharedParams.put("nature", new Value(natureLabel));
      }
      if (filterTopic) {
        sharedParams.put("topic", new Value(topicId));
      }
      if (filterOrg) {
        sharedParams.put("organization", new Value(orgId));
      }
      sharedParams.put("limit", new Value((long) maxEdges + 1));
      try (var statement = connection.prepare(expandCypher.toString())) {
        for (String seed : sortedFrontier) {
          Map<String, Value> params = new HashMap<>(sharedParams);
          try (var seedVal = new Value(seed)) {
            params.put("seed", seedVal);
            try (var rows = connection.execute(statement, params)) {
              KuzuCypher.check(rows);
              int seenForSeed = 0;
              while (rows.hasNext()) {
                seenForSeed++;
                if (seenForSeed > maxEdges) {
                  truncated = true;
                  break;
                }
                try (var row = rows.getNext();
                    var peerVal = row.getValue(0);
                    var countVal = row.getValue(1);
                    var evidenceVal = row.getValue(2)) {
                  String peer = peerVal.getValue();
                  String left = seed.compareTo(peer) < 0 ? seed : peer;
                  String right = seed.compareTo(peer) < 0 ? peer : seed;
                  Number strengthNum = countVal.getValue();
                  EdgeKey key = new EdgeKey(left, right);
                  collected.putIfAbsent(
                      key,
                      new RawEdge(left, right, strengthNum.longValue(), evidenceVal.getValue()));
                }
              }
            }
          }
          if (collected.size() > maxEdges) {
            truncated = true;
            break;
          }
        }
      }
    } finally {
      sharedParams.values().forEach(Value::close);
    }

    List<GraphCollaborationEdge> result = new ArrayList<>(Math.min(collected.size(), maxEdges));
    Map<String, GraphWorkEvidence> proofCache = new HashMap<>();
    try (var proofStmt = connection.prepare(PROOF_LOOKUP)) {
      for (RawEdge raw : collected.values()) {
        if (result.size() >= maxEdges) {
          truncated = true;
          break;
        }
        GraphWorkEvidence proof = resolveProof(proofStmt, raw.evidenceId(), proofCache);
        if (proof != null) {
          result.add(
              new GraphCollaborationEdge(raw.left(), raw.right(), raw.strength(), List.of(proof)));
        }
      }
    }
    return new Expansion(result, truncated);
  }

  private GraphWorkEvidence resolveProof(
      PreparedStatement proofStmt, String workId, Map<String, GraphWorkEvidence> cache) {
    if (cache.containsKey(workId)) {
      return cache.get(workId);
    }
    GraphWorkEvidence evidence = null;
    try (var idVal = new Value(workId);
        var rows = connection.execute(proofStmt, Map.of("id", idVal))) {
      KuzuCypher.check(rows);
      if (rows.hasNext()) {
        try (var row = rows.getNext();
            var id = row.getValue(0);
            var title = row.getValue(1);
            var origin = row.getValue(2)) {
          evidence = new GraphWorkEvidence(id.getValue(), title.getValue(), origin.getValue());
        }
      }
    }
    cache.put(workId, evidence);
    return evidence;
  }

  @Override
  public List<GraphScholarNode> findScholars(Collection<String> scholarIds) {
    if (scholarIds.isEmpty()) {
      return List.of();
    }
    TreeSet<String> uniqueSorted = new TreeSet<>(scholarIds);
    List<GraphScholarNode> result = new ArrayList<>();
    try (var statement = connection.prepare(FIND_ONE)) {
      for (String scholarId : uniqueSorted) {
        try (var idVal = new Value(scholarId);
            var rows = connection.execute(statement, Map.of("id", idVal))) {
          KuzuCypher.check(rows);
          if (rows.hasNext()) {
            try (var row = rows.getNext();
                var found = row.getValue(0)) {
              result.add(GraphScholarNode.identified(found.getValue(), revision));
            }
          }
        }
      }
    }
    return result;
  }

  @Override
  public boolean isAvailable() {
    return true; // Connection is already pinned by KuzuSnapshots.
  }

  private record RawEdge(String left, String right, long strength, String evidenceId) {}

  private record EdgeKey(String left, String right) implements Comparable<EdgeKey> {
    private static final Comparator<EdgeKey> ORDER =
        Comparator.comparing(EdgeKey::left).thenComparing(EdgeKey::right);

    @Override
    public int compareTo(EdgeKey other) {
      return ORDER.compare(this, other);
    }
  }
}
