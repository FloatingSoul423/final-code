package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.graph.application.CollaborationGraphRepository;
import com.cognitanexus.query.graph.domain.GraphCollaborationEdge;
import com.cognitanexus.query.graph.domain.GraphFilterCriteria;
import com.cognitanexus.query.graph.domain.GraphScholarNode;
import com.cognitanexus.query.graph.domain.GraphWorkEvidence;
import com.kuzudb.Connection;
import com.kuzudb.Value;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 按当前前沿从论文二部图展开合作边，固定取最小论文 ID 作为证据。
 *
 * <p>Kùzu 0.11 对 {@code WHERE a.id IN $frontier} 会退化为全表扫描（千万级 Scholar 节点耗时数十秒），
 * 因此改为逐节点主键点查 {@code MATCH (a:Scholar {id:$seed})}，确保在大图上毫秒级展开。
 */
final class KuzuCollaborationRepository implements CollaborationGraphRepository {

  private static final String EXPAND_ONE =
      """
      MATCH (a:Scholar {id:$seed})-[:Authored]->(w:Work)<-[:Authored]-(b:Scholar)
      WHERE b.id <> $seed AND w.kind = 'PAPER'
        AND ($nature = 'ALL' OR w.nature = $nature)
        AND ($topic = '' OR $topic IN w.topic_ids)
        AND ($organization = '' OR $organization IN w.organizations)
      WITH DISTINCT b.id AS peerId, w.id AS workId
      WITH peerId, count(*) AS strength, min(workId) AS evidence
      ORDER BY peerId LIMIT $limit
      MATCH (proof:Work {id: evidence})
      RETURN peerId, strength, proof.id, proof.title, proof.nature
      ORDER BY peerId
      """;

  private static final String FIND_ONE = "MATCH (s:Scholar {id:$id}) RETURN s.id";

  private final Connection connection;
  private final long revision;

  KuzuCollaborationRepository(Connection connection, long revision) {
    this.connection = connection;
    this.revision = revision;
  }

  @Override
  public Expansion expand(Collection<String> frontier, GraphFilterCriteria criteria, int maxEdges) {
    if (frontier.isEmpty()) {
      return Expansion.empty();
    }
    if (maxEdges <= 0) {
      return new Expansion(List.of(), true);
    }
    TreeSet<String> sortedFrontier = new TreeSet<>(frontier);
    TreeMap<EdgeKey, GraphCollaborationEdge> collected = new TreeMap<>();
    boolean truncated = false;
    try (var statement = connection.prepare(EXPAND_ONE);
        var nature = new Value(criteria.dataNatureLabel());
        var topic = new Value(criteria.topicId() == null ? "" : criteria.topicId());
        var organization =
            new Value(criteria.organization() == null ? "" : criteria.organization());
        var limit = new Value((long) maxEdges + 1)) {
      for (String seed : sortedFrontier) {
        try (var seedVal = new Value(seed);
            var rows =
                connection.execute(
                    statement,
                    Map.of(
                        "seed",
                        seedVal,
                        "nature",
                        nature,
                        "topic",
                        topic,
                        "organization",
                        organization,
                        "limit",
                        limit))) {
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
                var idVal = row.getValue(2);
                var titleVal = row.getValue(3);
                var originVal = row.getValue(4)) {
              String peer = peerVal.getValue();
              String left = seed.compareTo(peer) < 0 ? seed : peer;
              String right = seed.compareTo(peer) < 0 ? peer : seed;
              EdgeKey key = new EdgeKey(left, right);
              collected.putIfAbsent(
                  key,
                  new GraphCollaborationEdge(
                      left,
                      right,
                      countVal.getValue(),
                      List.of(
                          new GraphWorkEvidence(
                              idVal.getValue(), titleVal.getValue(), originVal.getValue()))));
            }
          }
        }
        if (collected.size() > maxEdges) {
          truncated = true;
          break;
        }
      }
    }
    List<GraphCollaborationEdge> result = new ArrayList<>(Math.min(collected.size(), maxEdges));
    for (GraphCollaborationEdge edge : collected.values()) {
      if (result.size() >= maxEdges) {
        truncated = true;
        break;
      }
      result.add(edge);
    }
    return new Expansion(result, truncated);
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

  private record EdgeKey(String left, String right) implements Comparable<EdgeKey> {
    private static final Comparator<EdgeKey> ORDER =
        Comparator.comparing(EdgeKey::left).thenComparing(EdgeKey::right);

    @Override
    public int compareTo(EdgeKey other) {
      return ORDER.compare(this, other);
    }
  }
}
