package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.platform.scope.DataNatureScope;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.ladybugdb.Connection;
import com.ladybugdb.LbugList;
import com.ladybugdb.Value;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class KuzuVectorIndex {

  static final String INDEX = "work_embedding";
  static final int MAX_DIMENSION = 4096;

  private KuzuVectorIndex() {}

  static void advanceUnchanged(Connection connection, long base, long target) {
    var metadata = metadata(connection);
    if (metadata == null || metadata.revision() != base) {
      return;
    }
    setRevision(connection, target);
  }

  /**
   * 增量更新向量表与水位。
   *
   * <p>规则：
   *
   * <ol>
   *   <li>若无受影响成果，直接推进向量修订水位；
   *   <li>若存在成果变更但未提供增量向量（常规 Inbox 回放），保持旧向量水位不变，继续以 503
   *       VIEW_UPDATING 拒绝陈旧召回（遵循 ADR-006 撤权守门规则）；
   *   <li>若同时提供了覆盖全部受影响公开论文的有效增量向量，则删除旧向量、写入新向量并推进水位。
   * </ol>
   */
  static void applyDelta(Connection connection, KuzuDelta batch) {
    var metadata = metadata(connection);
    if (metadata == null || metadata.revision() != batch.base().revision()) {
      return;
    }
    if (batch.affectedWorkIds().isEmpty()) {
      setRevision(connection, batch.target().revision());
      return;
    }
    if (batch.updatedEmbeddings().isEmpty()) {
      return;
    }
    for (String workId : batch.affectedWorkIds()) {
      var work = batch.publicWorks().get(workId);
      if (work != null && "PAPER".equals(work.kind())) {
        List<Float> vector = batch.updatedEmbeddings().get(workId);
        if (vector == null || !isValidVector(vector, metadata.dimension())) {
          return;
        }
      }
    }
    mutateVectors(
        connection,
        batch.affectedWorkIds(),
        batch.affectedWorkIds().stream()
            .filter(
                id -> {
                  var work = batch.publicWorks().get(id);
                  return work != null && "PAPER".equals(work.kind());
                })
            .collect(
                java.util.stream.Collectors.toMap(
                    id -> id, id -> batch.updatedEmbeddings().get(id))),
        batch.target().revision());
  }

  /**
   * 独立增量向量刷新：在写事务内删除撤权/替换向量、写入高引新论文向量并将向量水位推进到当前快照修订。
   *
   * <p>调用方须确保目标快照当前处于可写（增量）模式，且所有写入 ID 均属于当前快照中的公开 PAPER。
   */
  static int applyIncrementalUpdate(
      Connection connection,
      long targetRevision,
      String model,
      List<String> deleteIds,
      Map<String, List<Float>> upserts) {
    var metadata = metadata(connection);
    if (metadata == null) {
      throw new BusinessException(ErrorCode.VIEW_UPDATING, "当前快照未启用向量索引");
    }
    if (!metadata.model().equals(model)) {
      throw BusinessException.invalidArgument("向量模型与当前索引不一致");
    }
    if (upserts.size() + deleteIds.size() > 2000) {
      throw BusinessException.invalidArgument("单次增量向量更新上限为 2000 条");
    }
    for (var entry : upserts.entrySet()) {
      if (entry.getKey() == null
          || entry.getKey().isBlank()
          || entry.getValue() == null
          || !isValidVector(entry.getValue(), metadata.dimension())) {
        throw BusinessException.invalidArgument("向量维度或数值无效: " + entry.getKey());
      }
      if (!isPublicPaper(connection, entry.getKey())) {
        throw BusinessException.invalidArgument("向量目标不是当前公开论文: " + entry.getKey());
      }
    }
    List<String> toDelete = new ArrayList<>(deleteIds);
    toDelete.addAll(upserts.keySet());
    mutateVectors(connection, toDelete, upserts, targetRevision);
    return toDelete.size();
  }

  private static void mutateVectors(
      Connection connection,
      List<String> removeIds,
      Map<String, List<Float>> upserts,
      long targetRevision) {
    try (var remove = connection.prepare("MATCH (e:WorkEmbedding {id:$id}) DELETE e");
        var insert = connection.prepare("CREATE (:WorkEmbedding {id:$id, embedding:$embedding})")) {
      for (String workId : removeIds) {
        try (var idVal = new Value(workId);
            var deleted = connection.execute(remove, Map.of("id", idVal))) {
          KuzuCypher.check(deleted);
        }
      }
      for (var entry : upserts.entrySet()) {
        try (var idVal = new Value(entry.getKey());
            var vec = floatList(entry.getValue());
            var created =
                connection.execute(insert, Map.of("id", idVal, "embedding", vec.getValue()))) {
          KuzuCypher.check(created);
        }
      }
    }
    setRevision(connection, targetRevision);
  }

  private static boolean isPublicPaper(Connection connection, String workId) {
    try (var idVal = new Value(workId);
        var stmt =
            connection.prepare("MATCH (w:Work {id:$id}) WHERE w.kind = 'PAPER' RETURN w.id");
        var res = connection.execute(stmt, Map.of("id", idVal))) {
      KuzuCypher.check(res);
      return res.hasNext();
    }
  }

  private static void setRevision(Connection connection, long target) {
    try (var statement =
            connection.prepare("MATCH (m:EmbeddingMeta {id:'public'}) SET m.revision = $target");
        var revision = new Value(target);
        var result = connection.execute(statement, Map.of("target", revision))) {
      KuzuCypher.check(result);
    }
  }

  private static boolean isValidVector(List<Float> embedding, long expectedDim) {
    if (embedding.size() != expectedDim) {
      return false;
    }
    double norm = 0;
    for (Float c : embedding) {
      if (c == null || !Float.isFinite(c)) {
        return false;
      }
      norm += (double) c * c;
    }
    return norm >= Float.MIN_NORMAL && norm <= Float.MAX_VALUE;
  }

  static void verify(Connection connection) {
    if (metadata(connection) == null) {
      return;
    }
    try (var result =
        connection.query(
            "CALL SHOW_INDEXES() WHERE table_name = 'WorkEmbedding' AND index_name = '"
                + INDEX
                + "' AND index_type = 'HNSW' RETURN index_name")) {
      KuzuCypher.check(result);
      if (result.getNumTuples() != 1) {
        throw new IllegalStateException("Kuzu vector index is missing");
      }
    }
  }

  static List<Hit> search(Connection connection, long revision, Request request) {
    return search(connection, revision, request, false);
  }

  static List<Hit> search(Connection connection, long revision, Request request, boolean allReal) {
    var metadata = metadata(connection);
    if (metadata == null || metadata.revision() != revision) {
      throw new BusinessException(ErrorCode.VIEW_UPDATING, "当前版本的向量索引尚未发布");
    }
    if (!metadata.model().equals(request.model())
        || metadata.dimension() != request.embedding().size()) {
      throw BusinessException.invalidArgument("向量模型或维度与当前索引不一致");
    }
    // Kùzu 0.11 中 WITH node.id AS candidateId 后接 MATCH (w:Work {id:candidateId}) 无法下推主键索引，
    // 在 1 亿成果库上会触发全表 HashJoin（>100s / OOM）。
    // 拆分为「HNSW 召回有序候选 ID」+「按参数化主键点查 Work 详情」两步，凑满 limit 即止。
    List<Candidate> candidates = new ArrayList<>();
    try (var embedding = floatList(request.embedding());
        var candidateLimit = new Value(request.limit() * 5L);
        var statement =
            connection.prepare(
                """
                CALL QUERY_VECTOR_INDEX('WorkEmbedding','work_embedding',$embedding,$candidates)
                YIELD node, distance
                RETURN node.id, distance
                ORDER BY distance, node.id
                """);
        var result =
            connection.execute(
                statement,
                Map.of("embedding", embedding.getValue(), "candidates", candidateLimit))) {
      KuzuCypher.check(result);
      while (result.hasNext()) {
        try (var row = result.getNext();
            var id = row.getValue(0);
            var distance = row.getValue(1)) {
          Number score = distance.getValue();
          if (Double.isFinite(score.doubleValue())) {
            candidates.add(new Candidate(id.getValue(), score.doubleValue()));
          }
        }
      }
    }
    if (candidates.isEmpty()) {
      return List.of();
    }

    boolean filterNature =
        !"ALL".equals(request.dataNature()) && !(allReal && "REAL".equals(request.dataNature()));
    String lookupCypher =
        filterNature
            ? "MATCH (w:Work {id:$id}) WHERE w.kind = 'PAPER' AND w.nature = $nature RETURN w.id, w.title, w.nature"
            : "MATCH (w:Work {id:$id}) WHERE w.kind = 'PAPER' RETURN w.id, w.title, w.nature";
    var hits = new ArrayList<Hit>(Math.min(request.limit(), candidates.size()));
    try (var lookupStmt = connection.prepare(lookupCypher);
        var natureVal = filterNature ? new Value(request.dataNature()) : null) {
      for (Candidate candidate : candidates) {
        if (hits.size() >= request.limit()) {
          break;
        }
        try (var idVal = new Value(candidate.id());
            var result =
                connection.execute(
                    lookupStmt,
                    filterNature
                        ? Map.of("id", idVal, "nature", natureVal)
                        : Map.of("id", idVal))) {
          KuzuCypher.check(result);
          if (result.hasNext()) {
            try (var row = result.getNext();
                var id = row.getValue(0);
                var title = row.getValue(1);
                var dataNature = row.getValue(2)) {
              hits.add(
                  new Hit(
                      id.getValue(),
                      title.getValue(),
                      dataNature.getValue(),
                      candidate.distance()));
            }
          }
        }
      }
    }
    return List.copyOf(hits);
  }

  private record Candidate(String id, double distance) {}

  static java.util.Optional<Metadata> describe(Connection connection) {
    return java.util.Optional.ofNullable(metadata(connection));
  }

  private static Metadata metadata(Connection connection) {
    try (var table =
        connection.query("CALL SHOW_TABLES() WHERE name = 'EmbeddingMeta' RETURN name")) {
      KuzuCypher.check(table);
      if (table.getNumTuples() == 0) {
        return null;
      }
    }
    try (var result =
        connection.query(
            "MATCH (m:EmbeddingMeta {id:'public'}) RETURN m.model, m.dim, m.revision")) {
      KuzuCypher.check(result);
      if (result.getNumTuples() != 1) {
        throw new IllegalStateException("Kuzu vector metadata is missing");
      }
      try (var row = result.getNext();
          var model = row.getValue(0);
          var dim = row.getValue(1);
          var revision = row.getValue(2)) {
        return new Metadata(model.getValue(), dim.getValue(), revision.getValue());
      }
    }
  }

  private static LbugList floatList(List<Float> embedding) {
    Value[] items = embedding.stream().map(Value::new).toArray(Value[]::new);
    try {
      return new LbugList(items);
    } finally {
      for (Value item : items) {
        item.close();
      }
    }
  }

  record Request(String model, List<Float> embedding, String dataNature, Integer limit) {
    Request {
      limit = limit == null ? 20 : limit;
      if (model == null
          || model.isBlank()
          || model.length() > 80
          || embedding == null
          || embedding.isEmpty()
          || embedding.size() > MAX_DIMENSION
          || limit < 1
          || limit > 100) {
        throw BusinessException.invalidArgument("向量模型、维度或 limit 无效");
      }
      double norm = 0;
      for (Float coordinate : embedding) {
        if (coordinate == null || !Float.isFinite(coordinate)) {
          throw BusinessException.invalidArgument("向量只能包含有限数值");
        }
        norm += (double) coordinate * coordinate;
      }
      if (norm < Float.MIN_NORMAL || norm > Float.MAX_VALUE) {
        throw BusinessException.invalidArgument("向量范数超出支持范围");
      }
      embedding = List.copyOf(embedding);
      dataNature = DataNatureScope.label(DataNatureScope.normalize(dataNature));
    }
  }

  record Hit(String id, String title, String dataNature, double distance) {}

  record Metadata(String model, long dimension, long revision) {}
}
