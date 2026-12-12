package com.cognitanexus.query.kuzu;

import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.ladybugdb.Connection;
import com.ladybugdb.Database;
import com.ladybugdb.Value;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** 每代由一个库句柄提供读写，切换后由旧代最后一个查询释放旧句柄。 */
public final class KuzuSnapshots implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(KuzuSnapshots.class);
  static final int DEFAULT_QUERY_THREADS =
      Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));

  private final Path root;
  private final long bufferBytes;
  private final long timeoutMillis;
  private final int queryThreads;
  private final long acquireTimeoutMillis;
  private final long fastAcquireTimeoutMillis;
  private final Semaphore searchPermits;
  private final Semaphore fastPermits;
  private final boolean incremental;
  private final boolean luceneEnabled;
  private final Object activeLock = new Object();
  private volatile Snapshot active;
  private boolean closed;

  public KuzuSnapshots(Path root, long bufferBytes, long timeoutMillis, int maxConcurrentSearches) {
    this(
        root,
        bufferBytes,
        timeoutMillis,
        maxConcurrentSearches,
        false,
        DEFAULT_QUERY_THREADS,
        0L,
        false);
  }

  KuzuSnapshots(
      Path root,
      long bufferBytes,
      long timeoutMillis,
      int maxConcurrentSearches,
      boolean incremental) {
    this(
        root,
        bufferBytes,
        timeoutMillis,
        maxConcurrentSearches,
        incremental,
        DEFAULT_QUERY_THREADS,
        0L,
        false);
  }

  KuzuSnapshots(
      Path root,
      long bufferBytes,
      long timeoutMillis,
      int maxConcurrentSearches,
      boolean incremental,
      int queryThreads,
      long acquireTimeoutMillis) {
    this(
        root,
        bufferBytes,
        timeoutMillis,
        maxConcurrentSearches,
        incremental,
        queryThreads,
        acquireTimeoutMillis,
        false);
  }

  KuzuSnapshots(
      Path root,
      long bufferBytes,
      long timeoutMillis,
      int maxConcurrentSearches,
      boolean incremental,
      int queryThreads,
      long acquireTimeoutMillis,
      boolean luceneEnabled) {
    this.root = root;
    this.bufferBytes = bufferBytes;
    this.timeoutMillis = timeoutMillis;
    this.queryThreads = Math.max(1, queryThreads);
    this.acquireTimeoutMillis = Math.max(0L, acquireTimeoutMillis);
    this.fastAcquireTimeoutMillis =
        acquireTimeoutMillis > 0L ? Math.min(acquireTimeoutMillis, 2000L) : 500L;
    this.searchPermits = new Semaphore(maxConcurrentSearches, true);
    this.fastPermits = new Semaphore(Math.max(32, maxConcurrentSearches * 8), true);
    this.incremental = incremental;
    this.luceneEnabled = luceneEnabled;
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
      log.info("Loaded LadybugDB snapshot {}", id);
    } catch (IOException | RuntimeException | LinkageError ex) {
      // 保留已打开的句柄。搜索还需比较权威版本，不能以加载失败为由跳过版本校验。
      log.warn("Could not refresh LadybugDB snapshot {} ({})", pointer, ex.getMessage());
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
    return searchWithMode(generation, revision, snapshot, query, cursor, limit).hits();
  }

  SearchHits searchWithMode(
      String generation,
      long revision,
      String snapshot,
      KuzuSearchQuery query,
      KuzuSearchPageService.Cursor cursor,
      int limit) {
    if (luceneEnabled) {
      var expected = new KuzuSnapshotBuilder.Version(generation, revision);
      try (var pinned = acquire(expected)) {
        if (snapshot != null && !pinned.id.equals(snapshot)) {
          throw versionMismatch();
        }
        if (pinned.luceneUsable
            && pinned.lucene != null
            && pinned.lucene.matchesVersion(expected)) {
          return pinned.lucene.search(query, cursor, limit);
        }
      }
    }
    return readSession(
        generation,
        revision,
        snapshot,
        session ->
            searchOnConnection(session.connection(), query, cursor, limit, session.capabilities()));
  }

  static boolean isMultiTerm(String keyword) {
    return keyword != null && keyword.strip().split("\\s+").length >= 2;
  }

  static SearchHits searchOnConnection(
      Connection connection,
      KuzuSearchQuery query,
      KuzuSearchPageService.Cursor cursor,
      int limit,
      KuzuSnapshotBuilder.SnapshotCapabilities caps) {
    if ((query.yearFrom() != null || query.yearTo() != null) && !caps.searchYears()) {
      throw new BusinessException(ErrorCode.VIEW_UPDATING, "当前 Kùzu 快照的年份索引尚未发布");
    }
    boolean multiTerm = isMultiTerm(query.keyword());
    boolean tryConjunctive;
    if (cursor != null && cursor.conjunctive() != null) {
      tryConjunctive = cursor.conjunctive();
    } else {
      tryConjunctive = multiTerm;
    }
    List<Hit> hits = executeSearch(connection, query, cursor, limit, caps, tryConjunctive);
    if (cursor == null && tryConjunctive && hits.isEmpty()) {
      hits = executeSearch(connection, query, null, limit, caps, false);
      return new SearchHits(hits, false);
    }
    return new SearchHits(hits, tryConjunctive);
  }

  private static List<Hit> executeSearch(
      Connection connection,
      KuzuSearchQuery query,
      KuzuSearchPageService.Cursor cursor,
      int limit,
      KuzuSnapshotBuilder.SnapshotCapabilities caps,
      boolean conjunctive) {
    boolean withYears = caps.searchYears();
    boolean withFullText = caps.fullText();
    boolean filterNature =
        !"ALL".equals(query.nature()) && !(caps.allReal() && "REAL".equals(query.nature()));
    boolean filterKind = query.kind() != null;

    var cypher = new StringBuilder();
    cypher.append("CALL QUERY_FTS_INDEX('Work','work_text',$keyword");
    if (conjunctive) {
      cypher.append(", conjunctive := true");
    }
    cypher.append(")\n");

    List<String> predicates = new ArrayList<>();
    Map<String, Value> parameters = new HashMap<>();
    try {
      parameters.put("keyword", new Value(query.keyword()));
      parameters.put("limit", new Value((long) limit));
      if (filterNature) {
        parameters.put("nature", new Value(query.nature()));
        predicates.add("node.nature = $nature");
      }
      if (filterKind) {
        parameters.put("kind", new Value(query.kind()));
        predicates.add("node.kind = $kind");
      }
      if (query.topic() != null) {
        parameters.put("topic", new Value(query.topic()));
        predicates.add("$topic IN node.topic_ids");
      }
      if (query.organization() != null) {
        parameters.put("organization", new Value(query.organization()));
        predicates.add("$organization IN node.organizations");
      }
      if (query.yearFrom() != null) {
        parameters.put("yearFrom", new Value(query.yearFrom()));
        predicates.add("node.publication_year >= $yearFrom");
      }
      if (query.yearTo() != null) {
        parameters.put("yearTo", new Value(query.yearTo()));
        predicates.add("node.publication_year <= $yearTo");
      }
      if (cursor != null) {
        parameters.put("lastScore", new Value(cursor.score()));
        parameters.put("lastId", new Value(cursor.workId()));
        predicates.add("(score < $lastScore OR (score = $lastScore AND node.id > $lastId))");
      }
      if (!predicates.isEmpty()) {
        cypher.append("WHERE ").append(String.join("\n  AND ", predicates)).append('\n');
      }

      // 两段式检索（Kùzu 0.11 FTS SEMI_MASKER 优化）：
      // 1) FTS 阶段仅取 (node.id, score)，绝不让 SEMI_MASKER 提前扫描数百万行 Work.title / url 磁盘列；
      //    无额外 WHERE 过滤时直接下推 TOP := $top 到 FTS 内部算子，将 morsel 扫描量压缩到百级；
      // 2) 仅对最终胜出的 <= limit 条 workId 执行参数化 PRIMARY_KEY_SCAN 回查标题与元数据（~5ms）。
      boolean pushTopIntoFts = predicates.isEmpty();
      if (pushTopIntoFts) {
        long ftsTop = Math.max(limit * 6L, 128L);
        parameters.put("top", new Value(ftsTop));
        int insertAt = cypher.indexOf(")\n");
        cypher.insert(insertAt, ", TOP := $top");
        cypher.append("RETURN node.id, score\n");
        cypher.append("ORDER BY score DESC, node.id ASC\n");
        cypher.append("LIMIT $limit\n");
      } else if (cursor == null) {
        long prelimit = Math.max(limit * 6L, 128L);
        parameters.put("prelimit", new Value(prelimit));
        cypher.append("WITH node, score\n");
        cypher.append("ORDER BY score DESC\n");
        cypher.append("LIMIT $prelimit\n");
        cypher.append("RETURN node.id, score\n");
        cypher.append("ORDER BY score DESC, node.id ASC\n");
        cypher.append("LIMIT $limit\n");
      } else {
        cypher.append("RETURN node.id, score\n");
        cypher.append("ORDER BY score DESC, node.id ASC\n");
        cypher.append("LIMIT $limit\n");
      }

      List<ScoredId> scoredIds = new ArrayList<>(limit);
      try (var statement = connection.prepare(cypher.toString());
          var result = connection.execute(statement, parameters)) {
        KuzuCypher.check(result);
        while (result.hasNext()) {
          try (var row = result.getNext();
              var id = row.getValue(0);
              var score = row.getValue(1)) {
            scoredIds.add(new ScoredId(id.getValue(), score.getValue()));
          }
        }
      }
      if (scoredIds.isEmpty()) {
        return List.of();
      }
      return hydrateHits(connection, scoredIds, withYears, withFullText);
    } finally {
      parameters.values().forEach(Value::close);
    }
  }

  private static List<Hit> hydrateHits(
      Connection connection, List<ScoredId> scoredIds, boolean withYears, boolean withFullText) {
    StringBuilder pkCypher =
        new StringBuilder("MATCH (w:Work {id:$id}) RETURN w.title, w.kind, w.nature");
    if (withYears) {
      pkCypher.append(", w.publication_year");
    }
    if (withFullText) {
      pkCypher.append(", w.full_text_url_compact");
    }
    List<Hit> hits = new ArrayList<>(scoredIds.size());
    try (var pkStmt = connection.prepare(pkCypher.toString())) {
      for (ScoredId item : scoredIds) {
        try (var idVal = new Value(item.workId());
            var result = connection.execute(pkStmt, Map.of("id", idVal))) {
          KuzuCypher.check(result);
          if (!result.hasNext()) {
            continue;
          }
          try (var row = result.getNext();
              var title = row.getValue(0);
              var kind = row.getValue(1);
              var nature = row.getValue(2)) {
            int col = 3;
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
            KuzuUrlCodec.SourceLink source = KuzuUrlCodec.deriveSource(item.workId());
            hits.add(
                new Hit(
                    item.workId(),
                    item.score(),
                    title.getValue(),
                    kind.getValue(),
                    nature.getValue(),
                    pubYear,
                    fullTextUrl,
                    source == null ? null : source.sourceName(),
                    source == null ? null : source.sourceUrl()));
          }
        }
      }
    }
    return List.copyOf(hits);
  }

  private record ScoredId(String workId, double score) {}

  <T> T read(String generation, long revision, Function<Connection, T> query) {
    return readSession(generation, revision, null, session -> query.apply(session.connection()));
  }

  <T> T read(String generation, long revision, String snapshotId, Function<Connection, T> query) {
    return readSession(
        generation, revision, snapshotId, session -> query.apply(session.connection()));
  }

  <T> T readSession(String generation, long revision, Function<SnapshotSession, T> query) {
    return readSession(generation, revision, null, query);
  }

  <T> T readSession(
      String generation, long revision, String snapshotId, Function<SnapshotSession, T> query) {
    return executeRead(
        generation, revision, snapshotId, searchPermits, acquireTimeoutMillis, queryThreads, query);
  }

  <T> T readFast(String generation, long revision, Function<Connection, T> query) {
    return readFastSession(
        generation, revision, null, session -> query.apply(session.connection()));
  }

  <T> T readFastSession(
      String generation, long revision, String snapshotId, Function<SnapshotSession, T> query) {
    return executeRead(
        generation, revision, snapshotId, fastPermits, fastAcquireTimeoutMillis, 1, query);
  }

  private <T> T executeRead(
      String generation,
      long revision,
      String snapshotId,
      Semaphore permits,
      long waitMillis,
      int threads,
      Function<SnapshotSession, T> query) {
    if (!acquirePermit(permits, waitMillis)) {
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Kùzu 查询繁忙");
    }
    var expected = new KuzuSnapshotBuilder.Version(generation, revision);
    try (var snapshot = acquire(expected);
        var connection = new Connection(snapshot.database)) {
      if (snapshotId != null && !snapshot.id.equals(snapshotId)) {
        throw versionMismatch();
      }
      connection.setMaxNumThreadForExec(threads);
      connection.setQueryTimeout(timeoutMillis);
      KuzuCypher.run(connection, "BEGIN TRANSACTION READ ONLY");
      if (!expected.equals(KuzuSnapshotBuilder.readVersion(connection))) {
        throw versionMismatch();
      }
      T result = query.apply(new SnapshotSession(connection, snapshot.capabilities, !incremental));
      KuzuCypher.run(connection, "COMMIT");
      return result;
    } catch (BusinessException ex) {
      throw ex;
    } catch (RuntimeException ex) {
      log.warn("Kuzu search failed ({})", ex.getClass().getSimpleName());
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Kùzu 查询失败");
    } finally {
      permits.release();
    }
  }

  private static boolean acquirePermit(Semaphore permits, long waitMillis) {
    if (waitMillis <= 0L) {
      return permits.tryAcquire();
    }
    try {
      return permits.tryAcquire(waitMillis, TimeUnit.MILLISECONDS);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private Snapshot load(String id) {
    var directory = KuzuSnapshotBuilder.snapshotDirectory(root, id);
    var database = KuzuSnapshotBuilder.open(directory, bufferBytes, !incremental);
    try (var connection = new Connection(database)) {
      connection.setMaxNumThreadForExec(queryThreads);
      var version = KuzuSnapshotBuilder.readVersion(connection);
      var capabilities = KuzuSnapshotBuilder.readCapabilities(connection);
      LuceneWorkIndex lucene =
          luceneEnabled ? LuceneWorkIndex.tryOpen(directory, version, incremental) : null;
      return new Snapshot(id, database, version, capabilities, lucene);
    } catch (RuntimeException | LinkageError ex) {
      database.close();
      throw ex;
    }
  }

  Optional<KuzuSnapshotBuilder.Version> currentVersion() {
    Snapshot current = active;
    return current == null ? Optional.empty() : Optional.of(current.version);
  }

  boolean hasGraphScopes() {
    Snapshot current = active;
    return current != null && current.capabilities.graphScopes();
  }

  boolean isLuceneActive() {
    Snapshot current = active;
    return luceneEnabled && current != null && current.luceneUsable && current.lucene != null;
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
      KuzuDeltaApplier.apply(connection, batch, snapshot.capabilities.graphScopes());
      if (snapshot.capabilities.allReal()
          && batch.publicWorks().values().stream().anyMatch(w -> !"REAL".equals(w.nature()))) {
        snapshot.capabilities = snapshot.capabilities.withAllReal(false);
      }
      if (snapshot.luceneUsable && snapshot.lucene != null) {
        try {
          snapshot.lucene.applyDelta(batch);
        } catch (IOException | RuntimeException ex) {
          log.warn(
              "Companion Lucene delta replay failed at {}, falling back to LadybugDB FTS for snapshot {}: {}",
              batch.target(),
              snapshot.id,
              ex.getMessage());
          snapshot.luceneUsable = false;
        }
      }
      snapshot.version = batch.target();
    }
  }

  private Snapshot acquire(KuzuSnapshotBuilder.Version expected) {
    while (true) {
      Snapshot current = active;
      if (current == null || !current.version.equals(expected)) {
        throw versionMismatch();
      }
      if (current.tryRetain()) {
        return current;
      }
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

  record SearchHits(List<Hit> hits, boolean conjunctive, List<Integer> docIds) {
    SearchHits(List<Hit> hits, boolean conjunctive) {
      this(hits, conjunctive, List.of());
    }
  }

  record SnapshotSession(
      Connection connection,
      KuzuSnapshotBuilder.SnapshotCapabilities capabilities,
      boolean readOnly) {}

  private static final class Snapshot implements AutoCloseable {
    private final String id;
    private final Database database;
    private final LuceneWorkIndex lucene;
    private volatile boolean luceneUsable;
    private volatile KuzuSnapshotBuilder.Version version;
    private volatile KuzuSnapshotBuilder.SnapshotCapabilities capabilities;
    private final AtomicInteger leases = new AtomicInteger(1);

    private Snapshot(
        String id,
        Database database,
        KuzuSnapshotBuilder.Version version,
        KuzuSnapshotBuilder.SnapshotCapabilities capabilities,
        LuceneWorkIndex lucene) {
      this.id = id;
      this.database = database;
      this.version = version;
      this.capabilities = capabilities;
      this.lucene = lucene;
      this.luceneUsable = lucene != null;
    }

    private boolean tryRetain() {
      while (true) {
        int current = leases.get();
        if (current <= 0) {
          return false;
        }
        if (leases.compareAndSet(current, current + 1)) {
          return true;
        }
      }
    }

    @Override
    public void close() {
      if (leases.decrementAndGet() == 0) {
        if (lucene != null) {
          lucene.close();
        }
        database.close();
      }
    }
  }
}
