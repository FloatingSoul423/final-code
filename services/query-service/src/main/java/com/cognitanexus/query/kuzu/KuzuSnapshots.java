package com.cognitanexus.query.kuzu;

import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.kuzudb.Connection;
import com.kuzudb.Database;
import com.kuzudb.Value;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** 每代由一个库句柄提供读写，切换后由旧代最后一个查询释放旧句柄。 */
public final class KuzuSnapshots implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(KuzuSnapshots.class);
  private static final String SEARCH =
      """
      CALL QUERY_FTS_INDEX('Work','work_text',$keyword)
      WHERE ($nature = 'ALL' OR node.nature = $nature)
        AND ($kind = '' OR node.kind = $kind)
        AND (NOT $seek OR score < $lastScore OR (score = $lastScore AND node.id > $lastId))
      """;

  private final Path root;
  private final long bufferBytes;
  private final long timeoutMillis;
  private final Semaphore searchPermits;
  private final boolean incremental;
  private final Object activeLock = new Object();
  private Snapshot active;
  private boolean closed;

  public KuzuSnapshots(Path root, long bufferBytes, long timeoutMillis, int maxConcurrentSearches) {
    this(root, bufferBytes, timeoutMillis, maxConcurrentSearches, false);
  }

  KuzuSnapshots(
      Path root,
      long bufferBytes,
      long timeoutMillis,
      int maxConcurrentSearches,
      boolean incremental) {
    this.root = root;
    this.bufferBytes = bufferBytes;
    this.timeoutMillis = timeoutMillis;
    this.searchPermits = new Semaphore(maxConcurrentSearches);
    this.incremental = incremental;
  }

  @Scheduled(fixedDelayString = "${cn.query.kuzu.reload-interval-ms:5000}")
  synchronized void refresh() {
    Path pointer = root.resolve(KuzuSnapshotBuilder.ACTIVE);
    if (closed) {
      return;
    }
    try {
      if (Files.notExists(pointer)) {
        switchTo(null);
        return;
      }
      String id = Files.readString(pointer).strip();
      if (active != null && active.id.equals(id)) {
        return;
      }
      switchTo(load(id));
      log.info("Loaded Kuzu snapshot {}", id);
    } catch (IOException | RuntimeException | LinkageError ex) {
      // 保留已打开的句柄。搜索还需比较权威版本，不能以加载失败为由跳过版本校验。
      log.warn("Could not refresh Kuzu snapshot ({})", ex.getClass().getSimpleName());
    }
  }

  public List<Hit> search(
      String generation, long revision, String keyword, String nature, int limit) {
    var query = new KuzuSearchQuery(keyword, nature, null, null, null, limit);
    return search(generation, revision, null, query, null, limit);
  }

  List<Hit> search(
      String generation,
      long revision,
      String snapshot,
      KuzuSearchQuery query,
      KuzuSearchPageService.Cursor cursor,
      int limit) {
    return read(
        generation, revision, snapshot, connection -> search(connection, query, cursor, limit));
  }

  private static List<Hit> search(
      Connection connection,
      KuzuSearchQuery query,
      KuzuSearchPageService.Cursor cursor,
      int limit) {
    boolean withYears = KuzuSnapshotBuilder.hasSearchYears(connection);
    boolean withFullText = KuzuSnapshotBuilder.hasFullText(connection);
    if ((query.yearFrom() != null || query.yearTo() != null) && !withYears) {
      throw new BusinessException(ErrorCode.VIEW_UPDATING, "当前 Kùzu 快照的年份索引尚未发布");
    }
    var cypher = new StringBuilder(SEARCH);
    Map<String, Value> parameters = new HashMap<>();
    try {
      parameters.put("keyword", new Value(query.keyword()));
      parameters.put("nature", new Value(query.nature()));
      parameters.put("kind", new Value(query.kind() == null ? "" : query.kind()));
      parameters.put("seek", new Value(cursor != null));
      parameters.put("lastScore", new Value(cursor == null ? 0.0 : cursor.score()));
      parameters.put("lastId", new Value(cursor == null ? "" : cursor.workId()));
      parameters.put("limit", new Value((long) limit));
      if (query.topic() != null) {
        parameters.put("topic", new Value(query.topic()));
        cypher.append(" AND $topic IN node.topic_ids\n");
      }
      if (query.organization() != null) {
        parameters.put("organization", new Value(query.organization()));
        cypher.append(" AND $organization IN node.organizations\n");
      }
      if (query.yearFrom() != null) {
        parameters.put("yearFrom", new Value(query.yearFrom()));
        cypher.append(" AND node.publication_year >= $yearFrom\n");
      }
      if (query.yearTo() != null) {
        parameters.put("yearTo", new Value(query.yearTo()));
        cypher.append(" AND node.publication_year <= $yearTo\n");
      }
      cypher.append("RETURN node.id, score, node.title, node.kind, node.nature");
      if (withYears) {
        cypher.append(", node.publication_year");
      }
      if (withFullText) {
        cypher.append(", node.full_text_url_compact");
      }
      cypher.append("\nORDER BY score DESC, node.id ASC\nLIMIT $limit\n");
      try (var statement = connection.prepare(cypher.toString());
          var result = connection.execute(statement, parameters)) {
        KuzuCypher.check(result);
        List<Hit> hits = new ArrayList<>();
        while (result.hasNext()) {
          try (var row = result.getNext();
              var id = row.getValue(0);
              var score = row.getValue(1);
              var title = row.getValue(2);
              var kind = row.getValue(3);
              var nature = row.getValue(4)) {
            int col = 5;
            Integer pubYear = null;
            if (withYears) {
              try (var yr = row.getValue(col++)) {
                if (!yr.isNull()) {
                  Number n = yr.getValue();
                  pubYear = n.intValue();
                }
              }
            }
            String fullTextUrl = null;
            if (withFullText) {
              try (var compact = row.getValue(col)) {
                if (!compact.isNull()) {
                  fullTextUrl = KuzuUrlCodec.decodeCompact(compact.getValue());
                }
              }
            }
            String workId = id.getValue();
            KuzuUrlCodec.SourceLink source = KuzuUrlCodec.deriveSource(workId);
            hits.add(
                new Hit(
                    workId,
                    score.getValue(),
                    title.getValue(),
                    kind.getValue(),
                    nature.getValue(),
                    pubYear,
                    fullTextUrl,
                    source == null ? null : source.sourceName(),
                    source == null ? null : source.sourceUrl()));
          }
        }
        return List.copyOf(hits);
      }
    } finally {
      parameters.values().forEach(Value::close);
    }
  }

  <T> T read(String generation, long revision, Function<Connection, T> query) {
    return read(generation, revision, null, query);
  }

  <T> T read(String generation, long revision, String snapshotId, Function<Connection, T> query) {
    if (!searchPermits.tryAcquire()) {
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Kùzu 查询繁忙");
    }
    var expected = new KuzuSnapshotBuilder.Version(generation, revision);
    try (var snapshot = acquire(expected);
        var connection = new Connection(snapshot.database)) {
      if (snapshotId != null && !snapshot.id.equals(snapshotId)) {
        throw versionMismatch();
      }
      connection.setMaxNumThreadForExec(1);
      connection.setQueryTimeout(timeoutMillis);
      KuzuCypher.run(connection, "BEGIN TRANSACTION READ ONLY");
      if (!expected.equals(KuzuSnapshotBuilder.readVersion(connection))) {
        throw versionMismatch();
      }
      T result = query.apply(connection);
      KuzuCypher.run(connection, "COMMIT");
      return result;
    } catch (BusinessException ex) {
      throw ex;
    } catch (RuntimeException ex) {
      log.warn("Kuzu search failed ({})", ex.getClass().getSimpleName());
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Kùzu 查询失败");
    } finally {
      searchPermits.release();
    }
  }

  private Snapshot load(String id) {
    var directory = KuzuSnapshotBuilder.snapshotDirectory(root, id);
    var database = KuzuSnapshotBuilder.open(directory, bufferBytes, !incremental);
    try (var connection = new Connection(database)) {
      return new Snapshot(
          id,
          database,
          KuzuSnapshotBuilder.readVersion(connection),
          KuzuSnapshotBuilder.hasGraphScopes(connection));
    } catch (RuntimeException | LinkageError ex) {
      database.close();
      throw ex;
    }
  }

  Optional<KuzuSnapshotBuilder.Version> currentVersion() {
    synchronized (activeLock) {
      return active == null ? Optional.empty() : Optional.of(active.version);
    }
  }

  boolean hasGraphScopes() {
    synchronized (activeLock) {
      return active != null && active.graphScopes;
    }
  }

  String snapshotId(String generation, long revision) {
    try (var snapshot = acquire(new KuzuSnapshotBuilder.Version(generation, revision))) {
      return snapshot.id;
    }
  }

  synchronized int updateVectors(
      String generation,
      long revision,
      String model,
      List<String> deleteIds,
      Map<String, List<Float>> upserts) {
    if (!incremental) {
      throw new BusinessException(ErrorCode.VIEW_UPDATING, "当前 Kùzu 快照为只读模式，无法执行增量向量更新");
    }
    var expected = new KuzuSnapshotBuilder.Version(generation, revision);
    try (var snapshot = acquire(expected);
        var connection = new Connection(snapshot.database)) {
      connection.setMaxNumThreadForExec(1);
      connection.setQueryTimeout(timeoutMillis);
      KuzuCypher.run(connection, "BEGIN TRANSACTION");
      if (!expected.equals(KuzuSnapshotBuilder.readVersion(connection))) {
        throw versionMismatch();
      }
      int affected =
          KuzuVectorIndex.applyIncrementalUpdate(connection, revision, model, deleteIds, upserts);
      KuzuCypher.run(connection, "COMMIT");
      return affected;
    }
  }

  synchronized void apply(KuzuDelta batch) {
    if (!incremental) {
      throw new IllegalStateException("Kuzu incremental projection is disabled");
    }
    try (var snapshot = acquire(batch.base());
        var connection = new Connection(snapshot.database)) {
      connection.setMaxNumThreadForExec(1);
      connection.setQueryTimeout(timeoutMillis);
      KuzuDeltaApplier.apply(connection, batch, snapshot.graphScopes);
      snapshot.version = batch.target();
    }
  }

  private Snapshot acquire(KuzuSnapshotBuilder.Version expected) {
    synchronized (activeLock) {
      if (active == null || !active.version.equals(expected)) {
        throw versionMismatch();
      }
      active.retain();
      return active;
    }
  }

  private static BusinessException versionMismatch() {
    return new BusinessException(ErrorCode.VIEW_UPDATING, "Kùzu 快照与已发布视图版本不一致");
  }

  private void switchTo(Snapshot next) {
    Snapshot previous;
    synchronized (activeLock) {
      previous = active;
      active = next;
    }
    if (previous != null) {
      previous.close();
    }
  }

  @Override
  public synchronized void close() {
    closed = true;
    switchTo(null);
  }

  public record Hit(
      String id,
      double score,
      String title,
      String type,
      String dataNature,
      Integer publicationYear,
      String fullTextUrl,
      String sourceName,
      String sourceUrl) {
    public Hit(String id, double score, String title, String type, String dataNature) {
      this(id, score, title, type, dataNature, null, null, null, null);
    }
  }

  private static final class Snapshot implements AutoCloseable {
    private final String id;
    private final Database database;
    private volatile KuzuSnapshotBuilder.Version version;
    private final boolean graphScopes;
    private int leases = 1;

    private Snapshot(
        String id, Database database, KuzuSnapshotBuilder.Version version, boolean graphScopes) {
      this.id = id;
      this.database = database;
      this.version = version;
      this.graphScopes = graphScopes;
    }

    private synchronized void retain() {
      leases++;
    }

    @Override
    public synchronized void close() {
      if (--leases == 0) {
        database.close();
      }
    }
  }
}
