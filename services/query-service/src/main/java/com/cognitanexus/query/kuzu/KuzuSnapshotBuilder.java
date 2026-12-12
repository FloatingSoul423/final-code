package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.consistency.PublicBarrierGuard.BarrierSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ladybugdb.Connection;
import com.ladybugdb.Database;
import com.ladybugdb.LbugList;
import com.ladybugdb.SystemConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

/** 从同一发布版本的 Parquet 重建可独立打开的 Query 快照。 */
public final class KuzuSnapshotBuilder {

  static final String DATABASE = "projection.lbug";
  static final String ACTIVE = "active";
  static final String META_KEY = "public";
  static final String FTS_INDEX = "work_text";

  private KuzuSnapshotBuilder() {}

  public static void main(String[] args) throws IOException {
    String cmd = args.length > 0 ? args[0] : "";
    boolean building = "build".equals(cmd);
    boolean buildingTables = "build-tables".equals(cmd);
    boolean buildingFts = "build-fts".equals(cmd);
    boolean buildingFinalize = "build-finalize".equals(cmd);
    boolean buildingLucene = "build-lucene".equals(cmd);
    boolean publishing = "publish".equals(cmd);
    boolean benchmarking = "bench".equals(cmd);
    boolean benchmarkingLucene = "bench-lucene".equals(cmd);
    boolean benchmarkingScale = "bench-scale".equals(cmd);
    if (!((building || buildingTables) && (args.length == 4 || args.length == 5))
        && !(buildingFts && (args.length == 4 || args.length == 5))
        && !(buildingFinalize && (args.length == 5 || args.length == 6))
        && !(buildingLucene && (args.length == 4 || args.length == 5))
        && !(publishing && args.length == 4)
        && !((benchmarking || benchmarkingLucene || benchmarkingScale)
            && (args.length == 3 || args.length == 4))) {
      throw new IllegalArgumentException(
          "Usage: build|build-tables <snapshot-root> <parquet-directory> <buffer-mib> [threads] | "
              + "build-fts <snapshot-root> <snapshot-id> <buffer-mib> [threads] | "
              + "build-finalize <snapshot-root> <snapshot-id> <parquet-directory> <buffer-mib> [threads] | "
              + "build-lucene <snapshot-root> <snapshot-id> <parquet-directory> [threads] | "
              + "publish <snapshot-root> <snapshot-id> <buffer-mib> | "
              + "bench|bench-lucene|bench-scale <snapshot-root> <buffer-mib> [query-threads]");
    }
    Path root = Path.of(args[1]);
    if (buildingLucene) {
      int threads =
          args.length == 5
              ? Integer.parseInt(args[4])
              : Math.max(1, Math.min(12, Runtime.getRuntime().availableProcessors()));
      if (threads < 1) {
        throw new IllegalArgumentException("threads must be positive");
      }
      long docs = buildLucene(root, args[2], Path.of(args[3]), threads);
      System.out.println("LUCENE_BUILT snapshot=" + args[2] + " docs=" + docs);
      return;
    }
    int bufIdx =
        (benchmarking || benchmarkingLucene || benchmarkingScale) ? 2 : (buildingFinalize ? 4 : 3);
    long buffer = Math.multiplyExact(Long.parseLong(args[bufIdx]), 1024L * 1024L);
    if (buffer <= 0) {
      throw new IllegalArgumentException("buffer-mib must be positive");
    }
    if (building || buildingTables) {
      int threads = args.length == 5 ? Integer.parseInt(args[4]) : 1;
      if (threads < 1) {
        throw new IllegalArgumentException("threads must be positive");
      }
      System.out.println(
          building
              ? build(root, Path.of(args[2]), buffer, threads)
              : buildTables(root, Path.of(args[2]), buffer, threads));
    } else if (buildingFts) {
      int threads = args.length == 5 ? Integer.parseInt(args[4]) : 1;
      if (threads < 1) {
        throw new IllegalArgumentException("threads must be positive");
      }
      buildFts(root, args[2], buffer, threads);
    } else if (buildingFinalize) {
      int threads = args.length == 6 ? Integer.parseInt(args[5]) : 1;
      if (threads < 1) {
        throw new IllegalArgumentException("threads must be positive");
      }
      buildFinalize(root, args[2], Path.of(args[3]), buffer, threads);
    } else if (publishing) {
      publish(root, args[2], buffer);
    } else if (benchmarkingLucene) {
      int queryThreads =
          args.length == 4 ? Integer.parseInt(args[3]) : KuzuSnapshots.DEFAULT_QUERY_THREADS;
      if (queryThreads < 1) {
        throw new IllegalArgumentException("query-threads must be positive");
      }
      benchLucene(root, buffer, queryThreads);
    } else if (benchmarkingScale) {
      int queryThreads =
          args.length == 4 ? Integer.parseInt(args[3]) : KuzuSnapshots.DEFAULT_QUERY_THREADS;
      if (queryThreads < 1) {
        throw new IllegalArgumentException("query-threads must be positive");
      }
      benchScale(root, buffer, queryThreads);
    } else {
      int queryThreads =
          args.length == 4 ? Integer.parseInt(args[3]) : KuzuSnapshots.DEFAULT_QUERY_THREADS;
      if (queryThreads < 1) {
        throw new IllegalArgumentException("query-threads must be positive");
      }
      bench(root, buffer, queryThreads);
    }
  }

  static String build(Path root, Path input, long bufferBytes) throws IOException {
    return build(root, input, bufferBytes, 1);
  }

  private static String buildTables(Path root, Path input, long bufferBytes, int threads)
      throws IOException {
    Manifest manifest = Manifest.read(input.resolve("manifest.properties"));
    Files.createDirectories(root);
    String id = UUID.randomUUID().toString();
    Path directory = Files.createDirectory(root.resolve(id));
    try (var database = create(directory, bufferBytes);
        var connection = new Connection(database)) {
      connection.setMaxNumThreadForExec(threads);
      long t0 = System.nanoTime();
      copyGraphTables(connection, input, manifest);
      long t4 = System.nanoTime();
      reconcile(connection, manifest);
      logPhase("RECONCILE", t4);
      long tc = System.nanoTime();
      KuzuCypher.run(connection, "CHECKPOINT");
      logPhase("CHECKPOINT_TABLES", tc);
      logPhase("TOTAL_BUILD_TABLES", t0);
    }
    return id;
  }

  private static void buildFts(Path root, String id, long bufferBytes, int threads) {
    try (var database = open(snapshotDirectory(root, id), bufferBytes, false);
        var connection = new Connection(database)) {
      connection.setMaxNumThreadForExec(threads);
      long t5 = System.nanoTime();
      String ftsCols = ftsIndexColumns();
      KuzuCypher.run(
          connection, "CALL CREATE_FTS_INDEX('Work','" + FTS_INDEX + "',[" + ftsCols + "])");
      logPhase("CREATE_FTS_INDEX(" + ftsCols + ")", t5);
      long tc = System.nanoTime();
      KuzuCypher.run(connection, "CHECKPOINT");
      logPhase("CHECKPOINT_FTS", tc);
    }
  }

  private static void buildFinalize(Path root, String id, Path input, long bufferBytes, int threads)
      throws IOException {
    Manifest manifest = Manifest.read(input.resolve("manifest.properties"));
    try (var database = open(snapshotDirectory(root, id), bufferBytes, false);
        var connection = new Connection(database)) {
      connection.setMaxNumThreadForExec(threads);
      long t0 = System.nanoTime();
      if (manifest.embeddings() != null) {
        long t6 = System.nanoTime();
        boolean cacheEmbeddings = vectorCacheEmbeddings();
        buildEmbeddings(
            connection, input, manifest.embeddings(), manifest.revision(), cacheEmbeddings);
        logPhase("CREATE_VECTOR_INDEX(cache=" + cacheEmbeddings + ")", t6);
      }
      writeProjectionMeta(connection, manifest);
      long t7 = System.nanoTime();
      KuzuCypher.run(connection, "CHECKPOINT");
      logPhase("CHECKPOINT_FINALIZE", t7);
      logPhase("TOTAL_BUILD_FINALIZE", t0);
    }
  }

  private static String build(Path root, Path input, long bufferBytes, int threads)
      throws IOException {
    Manifest manifest = Manifest.read(input.resolve("manifest.properties"));
    Files.createDirectories(root);
    String id = UUID.randomUUID().toString();
    Path directory = Files.createDirectory(root.resolve(id));
    try (var database = create(directory, bufferBytes);
        var connection = new Connection(database)) {
      connection.setMaxNumThreadForExec(threads);
      long t0 = System.nanoTime();
      copyGraphTables(connection, input, manifest);
      long t4 = System.nanoTime();
      reconcile(connection, manifest);
      logPhase("RECONCILE", t4);
      long t5 = System.nanoTime();
      String ftsCols = ftsIndexColumns();
      KuzuCypher.run(
          connection, "CALL CREATE_FTS_INDEX('Work','" + FTS_INDEX + "',[" + ftsCols + "])");
      logPhase("CREATE_FTS_INDEX(" + ftsCols + ")", t5);
      if (manifest.embeddings() != null) {
        long t6 = System.nanoTime();
        boolean cacheEmbeddings = vectorCacheEmbeddings();
        buildEmbeddings(
            connection, input, manifest.embeddings(), manifest.revision(), cacheEmbeddings);
        logPhase("CREATE_VECTOR_INDEX(cache=" + cacheEmbeddings + ")", t6);
      }
      writeProjectionMeta(connection, manifest);
      long t7 = System.nanoTime();
      KuzuCypher.run(connection, "CHECKPOINT");
      logPhase("CHECKPOINT", t7);
      logPhase("TOTAL_BUILD", t0);
    }
    return id;
  }

  private static void copyGraphTables(Connection connection, Path input, Manifest manifest)
      throws IOException {
    KuzuCypher.run(
        connection,
        """
        CREATE NODE TABLE Work(
          id STRING PRIMARY KEY, title STRING, abstract_text STRING, kind STRING, nature STRING,
          topic_ids STRING[] DEFAULT [], organizations STRING[] DEFAULT [], publication_year INT32,
          full_text_url_compact STRING
        )
        """);
    KuzuCypher.run(connection, "CREATE NODE TABLE Scholar(id STRING PRIMARY KEY)");
    KuzuCypher.run(connection, "CREATE REL TABLE Authored(FROM Scholar TO Work)");
    if (manifest.citations() != null) {
      KuzuCypher.run(connection, "CREATE REL TABLE Cites(FROM Work TO Work)");
    }
    String columns =
        "id,title,abstract_text,kind,nature"
            + (manifest.scopeColumns() ? ",topic_ids,organizations" : "")
            + (manifest.yearColumn() ? ",publication_year" : "")
            + (manifest.fullTextColumn() ? ",full_text_url_compact" : "");
    long t0 = System.nanoTime();
    copy(connection, input, "Work(" + columns + ")", "works");
    logPhase("COPY Work", t0);
    long t1 = System.nanoTime();
    copy(connection, input, "Scholar", "scholars");
    logPhase("COPY Scholar", t1);
    long t2 = System.nanoTime();
    copy(connection, input, "Authored", "authorships");
    logPhase("COPY Authored", t2);
    if (manifest.citations() != null) {
      long t3 = System.nanoTime();
      copy(connection, input, "Cites", "citations");
      logPhase("COPY Cites", t3);
    }
  }

  private static void writeProjectionMeta(Connection connection, Manifest manifest) {
    KuzuCypher.run(
        connection,
        """
        CREATE NODE TABLE ProjectionMeta(
          id STRING PRIMARY KEY, generation STRING, revision INT64, graph_scopes BOOLEAN,
          year_indexed BOOLEAN, citations_indexed BOOLEAN, full_text_indexed BOOLEAN
        )
        """);
    KuzuCypher.run(
        connection,
        "CREATE (:ProjectionMeta {id: '"
            + META_KEY
            + "', generation: "
            + KuzuCypher.quote(manifest.generation())
            + ", revision: "
            + manifest.revision()
            + ", graph_scopes: "
            + manifest.scopeColumns()
            + ", year_indexed: "
            + manifest.yearColumn()
            + ", citations_indexed: "
            + (manifest.citations() != null)
            + ", full_text_indexed: "
            + manifest.fullTextColumn()
            + "})");
  }

  static long buildLucene(Path root, String id, Path parquetDir, int threads) throws IOException {
    Manifest manifest = Manifest.read(parquetDir.resolve("manifest.properties"));
    Path directory = snapshotDirectory(root, id);
    Version expected = new Version(manifest.generation(), manifest.revision());
    // 只读核验同目录 projection.lbug 版本与 manifest 严格一致，绝不修改原图库文件。
    try (var database = open(directory, 256L * 1024L * 1024L, true);
        var connection = new Connection(database)) {
      Version actual = readVersion(connection);
      if (!expected.equals(actual)) {
        throw new IllegalStateException(
            "Kuzu snapshot version " + actual + " differs from Parquet manifest " + expected);
      }
    }
    return LuceneWorkIndex.buildFromParquet(
        directory,
        parquetDir,
        expected,
        manifest.works(),
        manifest.scopeColumns(),
        manifest.yearColumn(),
        manifest.fullTextColumn(),
        threads);
  }

  static void publish(Path root, String id, long bufferBytes) throws IOException {
    // 先独立验证已关闭的快照，再写指针。失败目录留给运维核查，不影响当前活动版本。
    Path dir = snapshotDirectory(root, id);
    Version version;
    try (var database = open(dir, bufferBytes, true);
        var connection = new Connection(database)) {
      version = readVersion(connection);
      KuzuCypher.run(
          connection,
          "CALL QUERY_FTS_INDEX('Work','" + FTS_INDEX + "','verification') RETURN node.id LIMIT 1");
      KuzuVectorIndex.verify(connection);
    }
    LuceneWorkIndex.verify(dir, version);
    Path temporary = Files.createTempFile(root, "active-", ".tmp");
    try {
      Files.writeString(temporary, id + "\n");
      Files.move(
          temporary,
          root.resolve(ACTIVE),
          StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  static void bench(Path root, long bufferBytes, int queryThreads) throws IOException {
    String id = Files.readString(root.resolve(ACTIVE)).strip();
    String sampleWork = null;
    String citedWork = null;
    Version version;
    try (var database = open(snapshotDirectory(root, id), bufferBytes, true);
        var connection = new Connection(database)) {
      connection.setMaxNumThreadForExec(queryThreads);
      version = readVersion(connection);
      long tCap = System.nanoTime();
      SnapshotCapabilities caps = readCapabilities(connection);
      double capMs = (System.nanoTime() - tCap) / 1_000_000.0;
      long works = KuzuCypher.count(connection, "MATCH (:Work)");
      long scholars = KuzuCypher.count(connection, "MATCH (:Scholar)");
      long authorships = KuzuCypher.count(connection, "MATCH (:Scholar)-[:Authored]->(:Work)");
      long citations =
          caps.citations() ? KuzuCypher.count(connection, "MATCH (:Work)-[:Cites]->(:Work)") : -1L;
      System.out.printf(
          "BENCH_COUNTS snapshot=%s generation=%s revision=%d works=%d scholars=%d authorships=%d citations=%d allReal=%s capMs=%.2f queryThreads=%d bufferMiB=%d%n",
          id,
          version.generation(),
          version.revision(),
          works,
          scholars,
          authorships,
          citations,
          caps.allReal(),
          capMs,
          queryThreads,
          bufferBytes / (1024L * 1024L));
      logProcessMemory("AFTER_OPEN_AND_CAPS");

      try (var res = connection.query("MATCH (w:Work) RETURN w.id LIMIT 1")) {
        KuzuCypher.check(res);
        if (res.hasNext()) {
          try (var row = res.getNext();
              var v = row.getValue(0)) {
            sampleWork = v.getValue();
          }
        }
      }
      if (caps.citations()) {
        try (var res = connection.query("MATCH (:Work)-[:Cites]->(w:Work) RETURN w.id LIMIT 1")) {
          KuzuCypher.check(res);
          if (res.hasNext()) {
            try (var row = res.getNext();
                var v = row.getValue(0)) {
              citedWork = v.getValue();
            }
          }
        }
      }
      String s1 = null;
      String s2 = null;
      try (var res =
          connection.query(
              "MATCH (a:Scholar)-[:Authored]->(w:Work)<-[:Authored]-(b:Scholar) "
                  + "WHERE a.id <> b.id RETURN a.id, b.id LIMIT 1")) {
        KuzuCypher.check(res);
        if (res.hasNext()) {
          try (var row = res.getNext();
              var v0 = row.getValue(0);
              var v1 = row.getValue(1)) {
            s1 = v0.getValue();
            s2 = v1.getValue();
          }
        }
      }
      KuzuVectorIndex.Metadata vecMeta = KuzuVectorIndex.describe(connection).orElse(null);
      List<Float> sampleVector = null;
      if (vecMeta != null) {
        try (var res = connection.query("MATCH (e:WorkEmbedding) RETURN e.embedding LIMIT 1")) {
          KuzuCypher.check(res);
          if (res.hasNext()) {
            try (var row = res.getNext();
                var vecVal = row.getValue(0)) {
              LbugList list = new LbugList(vecVal);
              long size = list.getListSize();
              sampleVector = new ArrayList<>((int) size);
              for (long i = 0; i < size; i++) {
                try (var el = list.getListElement(i)) {
                  Number n = el.getValue();
                  sampleVector.add(n.floatValue());
                }
              }
            }
          }
        }
      }

      String[] keywords = {
        "neural network",
        "graph database",
        "quantum",
        "machine learning",
        "cancer",
        "transformer attention"
      };
      for (int pass = 1; pass <= 2; pass++) {
        String phase = pass == 1 ? "COLD" : "WARM";
        System.out.printf("=== BENCH_PASS %s (threads=%d) ===%n", phase, queryThreads);
        connection.setMaxNumThreadForExec(queryThreads);
        for (String kw : keywords) {
          long t0 = System.nanoTime();
          var query = new KuzuSearchQuery(kw, "REAL", null, null, null, 20);
          var outcome = KuzuSnapshots.searchOnConnection(connection, query, null, 21, caps);
          double ms = (System.nanoTime() - t0) / 1_000_000.0;
          System.out.printf(
              "BENCH_BM25[%s] kw=\"%s\" conjunctive=%s hits=%d ms=%.2f%n",
              phase, kw, outcome.conjunctive(), outcome.hits().size(), ms);
        }

        long ty = System.nanoTime();
        var yearQuery =
            new KuzuSearchQuery("machine learning", "REAL", null, null, null, 2020, 2025, 20);
        var yearOutcome = KuzuSnapshots.searchOnConnection(connection, yearQuery, null, 21, caps);
        System.out.printf(
            "BENCH_BM25_YEAR[%s] conjunctive=%s hits=%d ms=%.2f%n",
            phase,
            yearOutcome.conjunctive(),
            yearOutcome.hits().size(),
            (System.nanoTime() - ty) / 1_000_000.0);

        connection.setMaxNumThreadForExec(1);
        if (sampleWork != null) {
          long tl = System.nanoTime();
          var work = KuzuWorkLookup.find(connection, sampleWork, "REAL", version.revision(), caps);
          System.out.printf(
              "BENCH_WORK_DETAIL[%s] id=%s authors=%d cited=%s refs=%s ms=%.2f%n",
              phase,
              work.id(),
              work.authorCount(),
              work.inSiteCitedCount(),
              work.inSiteReferenceCount(),
              (System.nanoTime() - tl) / 1_000_000.0);
        }

        connection.setMaxNumThreadForExec(queryThreads);
        if (citedWork != null) {
          long tc1 = System.nanoTime();
          var cit1 =
              KuzuCitationIndex.query(
                  connection,
                  version.revision(),
                  new KuzuCitationIndex.Request(
                      citedWork, KuzuCitationIndex.Direction.BOTH, 1, 10, "REAL"),
                  caps.allReal(),
                  caps.citations());
          System.out.printf(
              "BENCH_CITATION_1HOP[%s] id=%s nodes=%d edges=%d truncated=%s ms=%.2f%n",
              phase,
              citedWork,
              cit1.nodes().size(),
              cit1.edges().size(),
              cit1.truncated(),
              (System.nanoTime() - tc1) / 1_000_000.0);

          long tc2 = System.nanoTime();
          var cit2 =
              KuzuCitationIndex.query(
                  connection,
                  version.revision(),
                  new KuzuCitationIndex.Request(
                      citedWork, KuzuCitationIndex.Direction.BOTH, 2, 10, "REAL"),
                  caps.allReal(),
                  caps.citations());
          System.out.printf(
              "BENCH_CITATION_2HOP[%s] id=%s nodes=%d edges=%d truncated=%s ms=%.2f%n",
              phase,
              citedWork,
              cit2.nodes().size(),
              cit2.edges().size(),
              cit2.truncated(),
              (System.nanoTime() - tc2) / 1_000_000.0);
        }

        if (s1 != null && s2 != null) {
          long ts = System.nanoTime();
          var sp =
              KuzuNativeShortestPath.tryFind(
                  connection,
                  s1,
                  s2,
                  com.cognitanexus.query.graph.domain.GraphFilterCriteria.realOnly(),
                  caps.allReal());
          System.out.printf(
              "BENCH_NATIVE_SHORTEST[%s] from=%s to=%s reachable=%s hops=%s ms=%.2f%n",
              phase,
              s1,
              s2,
              sp.map(r -> Boolean.toString(r.reachable())).orElse("fallback"),
              sp.map(r -> String.valueOf(r.hops())).orElse("-"),
              (System.nanoTime() - ts) / 1_000_000.0);
        }

        if (vecMeta != null && sampleVector != null) {
          long tv = System.nanoTime();
          var vecHits =
              KuzuVectorIndex.search(
                  connection,
                  version.revision(),
                  new KuzuVectorIndex.Request(vecMeta.model(), sampleVector, "REAL", 10),
                  caps.allReal());
          System.out.printf(
              "BENCH_VECTOR_HNSW[%s] model=%s hits=%d ms=%.2f%n",
              phase, vecMeta.model(), vecHits.size(), (System.nanoTime() - tv) / 1_000_000.0);
        }

        long to = System.nanoTime();
        var ov =
            KuzuAnalyticsQuery.overview(
                connection, version.generation(), version.revision(), "REAL", caps, true);
        System.out.printf(
            "BENCH_OVERVIEW[%s] works=%d scholars=%d authorships=%d citations=%s years=%d ms=%.2f%n",
            phase,
            ov.totalAchievements(),
            ov.distinctScholars(),
            ov.qualifiedAuthorships(),
            ov.inSiteCitations(),
            ov.byYear().size(),
            (System.nanoTime() - to) / 1_000_000.0);

        logProcessMemory("AFTER_PASS_" + phase);
      }
    }

    // 并发隔离验证（关闭上面的单连接句柄后单句柄重开，严守 64 GiB 内存上限）：
    // 2 个并发重查询槽（每槽 queryThreads 线程）+ 16 个快车道槽，4 个 BM25 + 6 个主键详情同时压入，
    // 验证 0 次 503、0 次超时，且快车道不被重查询阻塞。
    if (sampleWork != null) {
      String finalSample = sampleWork;
      String finalCited = citedWork != null ? citedWork : sampleWork;
      try (var snapshots =
          new KuzuSnapshots(root, bufferBytes, 30_000L, 2, false, queryThreads, 25_000L)) {
        snapshots.refresh();
        String snapId = snapshots.snapshotId(version.generation(), version.revision());
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
          List<Callable<String>> tasks = new ArrayList<>();
          String[] burstKws = {
            "neural network", "graph database", "machine learning", "transformer attention"
          };
          for (String kw : burstKws) {
            tasks.add(
                () -> {
                  long t = System.nanoTime();
                  var q = new KuzuSearchQuery(kw, "REAL", null, null, null, 20);
                  var res =
                      snapshots.searchWithMode(
                          version.generation(), version.revision(), snapId, q, null, 21);
                  return String.format(
                      "HEAVY kw=\"%s\" hits=%d ms=%.2f",
                      kw, res.hits().size(), (System.nanoTime() - t) / 1_000_000.0);
                });
          }
          for (int i = 0; i < 6; i++) {
            String target = (i % 2 == 0) ? finalSample : finalCited;
            tasks.add(
                () -> {
                  long t = System.nanoTime();
                  var w =
                      snapshots.readFastSession(
                          version.generation(),
                          version.revision(),
                          snapId,
                          session ->
                              KuzuWorkLookup.find(
                                  session.connection(),
                                  target,
                                  "REAL",
                                  version.revision(),
                                  session.capabilities()));
                  return String.format(
                      "FAST id=%s cited=%s ms=%.2f",
                      w.id(), w.inSiteCitedCount(), (System.nanoTime() - t) / 1_000_000.0);
                });
          }
          long tb = System.nanoTime();
          List<Future<String>> futures = pool.invokeAll(tasks);
          int ok = 0;
          int fail = 0;
          for (Future<String> f : futures) {
            try {
              System.out.println("BENCH_CONCURRENT_10 " + f.get());
              ok++;
            } catch (Exception ex) {
              System.out.println("BENCH_CONCURRENT_10 FAIL " + ex.getMessage());
              fail++;
            }
          }
          System.out.printf(
              "BENCH_CONCURRENT_10_SUMMARY ok=%d fail=%d wallMs=%.2f%n",
              ok, fail, (System.nanoTime() - tb) / 1_000_000.0);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
        } finally {
          pool.shutdownNow();
        }
        logProcessMemory("AFTER_CONCURRENT_10");
      }
    }
  }

  static void benchLucene(Path root, long bufferBytes, int queryThreads) throws IOException {
    String id = Files.readString(root.resolve(ACTIVE)).strip();
    try (var snapshots =
        new KuzuSnapshots(root, bufferBytes, 30_000L, 2, false, queryThreads, 25_000L, true)) {
      snapshots.refresh();
      Version version = snapshots.currentVersion().orElseThrow();
      String snapId = snapshots.snapshotId(version.generation(), version.revision());
      System.out.printf(
          "BENCH_LUCENE_INIT snapshot=%s generation=%s revision=%d luceneActive=%s bufferMiB=%d queryThreads=%d%n",
          snapId,
          version.generation(),
          version.revision(),
          snapshots.isLuceneActive(),
          bufferBytes / (1024L * 1024L),
          queryThreads);
      if (!snapshots.isLuceneActive()) {
        throw new IllegalStateException("Companion Lucene index is not active for " + snapId);
      }
      logProcessMemory("LUCENE_AFTER_OPEN");

      String sampleWork =
          snapshots.readFast(
              version.generation(),
              version.revision(),
              conn -> {
                try (var res = conn.query("MATCH (w:Work) RETURN w.id LIMIT 1")) {
                  KuzuCypher.check(res);
                  if (!res.hasNext()) {
                    return null;
                  }
                  try (var row = res.getNext();
                      var v = row.getValue(0)) {
                    return (String) v.getValue();
                  }
                }
              });
      String citedWork =
          snapshots.readFast(
              version.generation(),
              version.revision(),
              conn -> {
                try (var res = conn.query("MATCH (:Work)-[:Cites]->(w:Work) RETURN w.id LIMIT 1")) {
                  KuzuCypher.check(res);
                  if (!res.hasNext()) {
                    return null;
                  }
                  try (var row = res.getNext();
                      var v = row.getValue(0)) {
                    return (String) v.getValue();
                  }
                }
              });

      String[] keywords = {
        "neural network",
        "graph database",
        "quantum",
        "machine learning",
        "cancer",
        "transformer attention"
      };
      for (int pass = 1; pass <= 2; pass++) {
        String phase = pass == 1 ? "COLD" : "WARM";
        System.out.printf("=== BENCH_LUCENE_PASS %s ===%n", phase);
        for (String kw : keywords) {
          long t0 = System.nanoTime();
          var q = new KuzuSearchQuery(kw, "REAL", null, null, null, 20);
          var out =
              snapshots.searchWithMode(
                  version.generation(), version.revision(), snapId, q, null, 21);
          double ms = (System.nanoTime() - t0) / 1_000_000.0;
          System.out.printf(
              "BENCH_LUCENE_BM25[%s] kw=\"%s\" conjunctive=%s hits=%d ms=%.2f%n",
              phase, kw, out.conjunctive(), out.hits().size(), ms);
        }

        long ty = System.nanoTime();
        var yq = new KuzuSearchQuery("machine learning", "REAL", null, null, null, 2020, 2025, 20);
        var yout =
            snapshots.searchWithMode(
                version.generation(), version.revision(), snapId, yq, null, 21);
        System.out.printf(
            "BENCH_LUCENE_YEAR[%s] conjunctive=%s hits=%d ms=%.2f%n",
            phase, yout.conjunctive(), yout.hits().size(), (System.nanoTime() - ty) / 1_000_000.0);

        // Verify page 1 -> page 2 searchAfter pagination latency
        if (yout.hits().size() > 20 && yout.docIds().size() >= 20) {
          var lastHit = yout.hits().get(19);
          var cursor =
              new KuzuSearchPageService.Cursor(
                  "bench",
                  lastHit.score(),
                  lastHit.id(),
                  yout.conjunctive(),
                  yout.docIds().get(19));
          long tp2 = System.nanoTime();
          var page2 =
              snapshots.searchWithMode(
                  version.generation(), version.revision(), snapId, yq, cursor, 21);
          System.out.printf(
              "BENCH_LUCENE_PAGE2[%s] hits=%d ms=%.2f%n",
              phase, page2.hits().size(), (System.nanoTime() - tp2) / 1_000_000.0);
        }
        logProcessMemory("LUCENE_AFTER_" + phase);
      }

      // 100 并发混合压测（100 个并发线程发出 500 条请求：80% 多样化未缓存 Lucene 检索/年份筛选 + 20% Kùzu 详情点查）
      String[] diverseQueries = {
        "neural network",
        "graph database",
        "quantum computing",
        "machine learning",
        "breast cancer",
        "transformer attention",
        "protein folding",
        "climate change",
        "reinforcement learning",
        "single cell rna",
        "black hole",
        "battery lithium",
        "natural language processing",
        "computer vision",
        "distributed systems",
        "gene editing crispr",
        "solar cell perovskite",
        "autonomous driving",
        "federated learning",
        "large language model",
        "deep learning medical",
        "blockchain consensus",
        "robotics manipulation",
        "drug discovery",
        "semiconductor silicon"
      };
      int vus = 100;
      runMixedLoad(
          "100VU_COLD_BURST",
          snapshots,
          version,
          snapId,
          diverseQueries,
          sampleWork,
          citedWork,
          vus,
          500);
      runMixedLoad(
          "100VU_STEADY",
          snapshots,
          version,
          snapId,
          diverseQueries,
          sampleWork,
          citedWork,
          vus,
          1000);
      logProcessMemory("LUCENE_AFTER_100VU");
    }
  }

  /**
   * 千级/万级虚拟线程高并发基准（Java 21 Virtual Threads）：分层透明报告 0% 缓存原始引擎极限、
   * 真实 Zipf+L1+Singleflight 持续并发（1,000 VU / 10,000 VU）与 10,000 VU 冷缓存瞬时洪峰。
   */
  static void benchScale(Path root, long bufferBytes, int queryThreads) throws IOException {
    try (var snapshots =
        new KuzuSnapshots(root, bufferBytes, 30_000L, 2, false, queryThreads, 25_000L, true)) {
      snapshots.refresh();
      Version version = snapshots.currentVersion().orElseThrow();
      String snapId = snapshots.snapshotId(version.generation(), version.revision());
      BarrierSnapshot barrier =
          new BarrierSnapshot(
              version.revision(),
              version.revision(),
              version.revision(),
              version.revision(),
              version.generation());
      System.out.printf(
          "BENCH_SCALE_INIT snapshot=%s generation=%s revision=%d luceneActive=%s bufferMiB=%d queryThreads=%d cpus=%d%n",
          snapId,
          version.generation(),
          version.revision(),
          snapshots.isLuceneActive(),
          bufferBytes / (1024L * 1024L),
          queryThreads,
          Runtime.getRuntime().availableProcessors());
      if (!snapshots.isLuceneActive()) {
        throw new IllegalStateException("Companion Lucene index is not active for " + snapId);
      }

      List<String> sampleWorks =
          snapshots.readFast(
              version.generation(),
              version.revision(),
              conn -> {
                List<String> ids = new ArrayList<>();
                try (var res = conn.query("MATCH (w:Work) RETURN w.id LIMIT 10")) {
                  KuzuCypher.check(res);
                  while (res.hasNext()) {
                    try (var row = res.getNext();
                        var v = row.getValue(0)) {
                      String wid = v.getValue();
                      if (wid != null && !wid.isBlank()) {
                        ids.add(wid);
                      }
                    }
                  }
                }
                return ids;
              });
      if (sampleWorks.isEmpty()) {
        throw new IllegalStateException("No sample works found in snapshot " + snapId);
      }

      String[] hotTerms = {
        "neural network",
        "machine learning",
        "graph database",
        "quantum computing",
        "transformer attention",
        "breast cancer",
        "protein folding",
        "climate change",
        "reinforcement learning",
        "single cell rna",
        "black hole",
        "battery lithium",
        "natural language processing",
        "computer vision",
        "distributed systems",
        "gene editing crispr",
        "solar cell perovskite",
        "autonomous driving",
        "federated learning",
        "large language model",
        "deep learning medical",
        "blockchain consensus",
        "robotics manipulation",
        "drug discovery",
        "semiconductor silicon",
        "alzheimer disease",
        "carbon capture",
        "superconductor graphene",
        "knowledge graph",
        "edge computing",
        "differential privacy",
        "microbiome gut",
        "quantum cryptography",
        "photovoltaic efficiency",
        "speech recognition",
        "cancer immunotherapy",
        "molecular dynamics",
        "database indexing",
        "wireless communication",
        "autonomous navigation",
        "magnetic resonance",
        "stem cell therapy",
        "catalyst hydrogen",
        "satellite remote sensing",
        "compiler optimization",
        "formal verification",
        "causal inference",
        "multimodal learning",
        "diffusion model",
        "sparse matrix"
      };
      String[] tailModifiers = {
        "analysis",
        "optimization",
        "survey",
        "framework",
        "detection",
        "synthesis",
        "simulation",
        "prediction",
        "classification",
        "architecture",
        "benchmark",
        "evaluation",
        "dynamics",
        "mechanism",
        "modeling",
        "design",
        "algorithm",
        "system",
        "method",
        "review"
      };

      // 预热热索引页与 10 条详情样本，使稳态压测反映真实运行态 OS Page Cache
      long tw = System.nanoTime();
      for (int i = 0; i < 25; i++) {
        var q = new KuzuSearchQuery(hotTerms[i], "REAL", null, null, null, 20);
        snapshots.searchWithMode(version.generation(), version.revision(), snapId, q, null, 21);
      }
      for (String wid : sampleWorks) {
        snapshots.readFastSession(
            version.generation(),
            version.revision(),
            snapId,
            session ->
                KuzuWorkLookup.find(
                    session.connection(), wid, "REAL", version.revision(), session.capabilities()));
      }
      System.out.printf(
          "BENCH_SCALE_WARMUP queries=25 details=%d ms=%.2f%n",
          sampleWorks.size(), (System.nanoTime() - tw) / 1_000_000.0);
      logProcessMemory("SCALE_AFTER_WARMUP");

      // Tier 1A: 1,000 VU 纯 Lucene 原始 0% 缓存极限（每 VU 2 请求 = 2,000 未缓存请求，零思考时间）
      runScaleRawBurst(
          "1000VU_LUCENE_RAW",
          snapshots,
          version,
          snapId,
          hotTerms,
          tailModifiers,
          sampleWorks,
          1000,
          2,
          0.0);
      // Tier 1B: 1,000 VU 混合原始 0% 缓存极限（80% Lucene + 20% Kùzu 详情，2,000 请求，零思考时间）
      runScaleRawBurst(
          "1000VU_MIXED_RAW",
          snapshots,
          version,
          snapId,
          hotTerms,
          tailModifiers,
          sampleWorks,
          1000,
          2,
          0.20);
      logProcessMemory("SCALE_AFTER_1000VU_RAW");

      // Tier 2: 1,000 活跃并发用户持续 10s（1s 平均思考时间，80% 搜索[80% Zipf 热词 + 20% 未缓存长尾] + 20% 详情）
      runScaleRealisticSustained(
          "1000VU_REALISTIC_10S",
          snapshots,
          barrier,
          version,
          snapId,
          hotTerms,
          tailModifiers,
          sampleWorks,
          1000,
          10,
          500,
          1500,
          0.20,
          0.80,
          1024);
      logProcessMemory("SCALE_AFTER_1000VU_REALISTIC");

      // Tier 3: 10,000 活跃并发用户持续 10s（4s 平均思考时间，85% 搜索[85% Zipf 热词 + 15% 未缓存长尾] + 15% 详情）
      runScaleRealisticSustained(
          "10000VU_REALISTIC_10S",
          snapshots,
          barrier,
          version,
          snapId,
          hotTerms,
          tailModifiers,
          sampleWorks,
          10_000,
          10,
          2000,
          6000,
          0.15,
          0.85,
          2048);
      logProcessMemory("SCALE_AFTER_10000VU_REALISTIC");

      // Tier 4A: 10,000 VU 纯热点冷缓存击穿（0 思考时间、空缓存同时释放 10,000 虚拟线程打向 50 个冷热键）
      runScaleTsunamiBurst(
          "10000VU_HOT_STAMPEDE", snapshots, barrier, snapId, hotTerms, tailModifiers, 10_000, 0.0);
      // Tier 4B: 10,000 VU 混合冷缓存瞬时洪峰（90% 40 个冷热键 + 10% = 1,000 条唯一长尾）
      runScaleTsunamiBurst(
          "10000VU_MIXED_TSUNAMI",
          snapshots,
          barrier,
          snapId,
          hotTerms,
          tailModifiers,
          10_000,
          0.10);
      logProcessMemory("SCALE_AFTER_10000VU_TSUNAMI");
    }
  }

  private static void runScaleRawBurst(
      String label,
      KuzuSnapshots snapshots,
      Version version,
      String snapId,
      String[] hotTerms,
      String[] tailModifiers,
      List<String> sampleWorks,
      int vus,
      int requestsPerVu,
      double detailRatio)
      throws IOException {
    List<Double> searchE2e = java.util.Collections.synchronizedList(new ArrayList<>());
    List<Double> searchSvc = java.util.Collections.synchronizedList(new ArrayList<>());
    List<Double> detailE2e = java.util.Collections.synchronizedList(new ArrayList<>());
    List<Double> detailSvc = java.util.Collections.synchronizedList(new ArrayList<>());
    AtomicInteger searchErrors = new AtomicInteger();
    AtomicInteger detailErrors = new AtomicInteger();
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch ready = new CountDownLatch(vus);
    long[] burstStartHolder = new long[1];
    int totalRequests = vus * requestsPerVu;

    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> futures = new ArrayList<>(vus);
      for (int v = 0; v < vus; v++) {
        final int vuId = v;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    startGate.await();
                  } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  long arrivalNanos = burstStartHolder[0];
                  for (int r = 0; r < requestsPerVu; r++) {
                    int seq = vuId * requestsPerVu + r;
                    boolean doDetail =
                        detailRatio > 0.0 && ((seq % 100) < (int) Math.round(detailRatio * 100));
                    long tSvc = System.nanoTime();
                    if (doDetail) {
                      String wid = sampleWorks.get(seq % sampleWorks.size());
                      try {
                        snapshots.readFastSession(
                            version.generation(),
                            version.revision(),
                            snapId,
                            session ->
                                KuzuWorkLookup.find(
                                    session.connection(),
                                    wid,
                                    "REAL",
                                    version.revision(),
                                    session.capabilities()));
                        long done = System.nanoTime();
                        detailE2e.add((done - arrivalNanos) / 1_000_000.0);
                        detailSvc.add((done - tSvc) / 1_000_000.0);
                        arrivalNanos = done;
                      } catch (RuntimeException ex) {
                        detailErrors.incrementAndGet();
                        arrivalNanos = System.nanoTime();
                      }
                    } else {
                      String kw = hotTerms[seq % 25];
                      boolean withYear = (seq % 3 == 0);
                      int yearFrom = 2015 + (seq % 6);
                      var q =
                          withYear
                              ? new KuzuSearchQuery(
                                  kw, "REAL", null, null, null, yearFrom, 2025, 20)
                              : new KuzuSearchQuery(kw, "REAL", null, null, null, 20);
                      try {
                        snapshots.searchWithMode(
                            version.generation(), version.revision(), snapId, q, null, 21);
                        long done = System.nanoTime();
                        searchE2e.add((done - arrivalNanos) / 1_000_000.0);
                        searchSvc.add((done - tSvc) / 1_000_000.0);
                        arrivalNanos = done;
                      } catch (RuntimeException ex) {
                        searchErrors.incrementAndGet();
                        arrivalNanos = System.nanoTime();
                      }
                    }
                  }
                }));
      }
      ready.await();
      long tb = System.nanoTime();
      burstStartHolder[0] = tb;
      startGate.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
      double wallSec = (System.nanoTime() - tb) / 1_000_000_000.0;
      int totalErrors = searchErrors.get() + detailErrors.get();
      printPercentiles("BENCH_" + label + "_SEARCH_E2E", searchE2e);
      printPercentiles("BENCH_" + label + "_SEARCH_SVC", searchSvc);
      if (detailRatio > 0.0) {
        printPercentiles("BENCH_" + label + "_DETAIL_E2E", detailE2e);
        printPercentiles("BENCH_" + label + "_DETAIL_SVC", detailSvc);
      }
      System.out.printf(
          "BENCH_%s_SUMMARY vus=%d requests=%d ok=%d searchErr=%d detailErr=%d errorRate=%.4f%% wallSec=%.2f rps=%.1f cache=OFF%n",
          label,
          vus,
          totalRequests,
          totalRequests - totalErrors,
          searchErrors.get(),
          detailErrors.get(),
          100.0 * totalErrors / Math.max(1, totalRequests),
          wallSec,
          (totalRequests - totalErrors) / Math.max(wallSec, 0.001));
    } catch (Exception ex) {
      throw new IOException(label + " raw scale benchmark failed", ex);
    }
  }

  private static void runScaleRealisticSustained(
      String label,
      KuzuSnapshots snapshots,
      BarrierSnapshot barrier,
      Version version,
      String snapId,
      String[] hotTerms,
      String[] tailModifiers,
      List<String> sampleWorks,
      int vus,
      int durationSeconds,
      int minThinkMs,
      int maxThinkMs,
      double detailRatio,
      double hotSearchRatio,
      int cacheEntries)
      throws IOException {
    KuzuSearchCache cache =
        new KuzuSearchCache(
            snapshots, new ObjectMapper(), null, cacheEntries, Duration.ofSeconds(60));
    double[] zipfCdf = buildZipfCdf(hotTerms.length, 0.9);
    List<Double> searchE2e = java.util.Collections.synchronizedList(new ArrayList<>(16_384));
    List<Double> searchSvc = java.util.Collections.synchronizedList(new ArrayList<>(16_384));
    List<Double> detailE2e = java.util.Collections.synchronizedList(new ArrayList<>(4_096));
    List<Double> detailSvc = java.util.Collections.synchronizedList(new ArrayList<>(4_096));
    AtomicInteger searchErrors = new AtomicInteger();
    AtomicInteger detailErrors = new AtomicInteger();
    AtomicLong uniqueTailSeq = new AtomicLong();
    LongAdder totalIssued = new LongAdder();
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch ready = new CountDownLatch(vus);

    long durationNanos = Duration.ofSeconds(durationSeconds).toNanos();
    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> futures = new ArrayList<>(vus);
      long[] startAndDeadline = new long[2];
      for (int v = 0; v < vus; v++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    startGate.await();
                  } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  ThreadLocalRandom rng = ThreadLocalRandom.current();
                  long testStart = startAndDeadline[0];
                  long deadline = startAndDeadline[1];
                  // 错峰启动并统一从 scheduledStart 计时以如实计入排队等待
                  int initialStagger = rng.nextInt(Math.max(1, maxThinkMs));
                  long scheduledStart = testStart + initialStagger * 1_000_000L;
                  if (scheduledStart >= deadline || !sleepUntil(scheduledStart)) {
                    return;
                  }
                  while (scheduledStart < deadline && System.nanoTime() < deadline) {
                    totalIssued.increment();
                    long tSvc = System.nanoTime();
                    if (rng.nextDouble() < detailRatio) {
                      String wid = sampleWorks.get(rng.nextInt(sampleWorks.size()));
                      try {
                        snapshots.readFastSession(
                            version.generation(),
                            version.revision(),
                            snapId,
                            session ->
                                KuzuWorkLookup.find(
                                    session.connection(),
                                    wid,
                                    "REAL",
                                    version.revision(),
                                    session.capabilities()));
                        long done = System.nanoTime();
                        detailE2e.add((done - scheduledStart) / 1_000_000.0);
                        detailSvc.add((done - tSvc) / 1_000_000.0);
                      } catch (RuntimeException ex) {
                        detailErrors.incrementAndGet();
                      }
                    } else {
                      KuzuSearchQuery q;
                      if (rng.nextDouble() < hotSearchRatio) {
                        int hotIdx = sampleZipf(zipfCdf, rng.nextDouble());
                        boolean withYear = (hotIdx % 4 == 0);
                        q =
                            withYear
                                ? new KuzuSearchQuery(
                                    hotTerms[hotIdx], "REAL", null, null, null, 2020, 2025, 20)
                                : new KuzuSearchQuery(
                                    hotTerms[hotIdx], "REAL", null, null, null, 20);
                      } else {
                        q =
                            buildUniqueTailQuery(
                                uniqueTailSeq.getAndIncrement(), hotTerms, tailModifiers);
                      }
                      try {
                        cache.searchWithMode(barrier, snapId, q, null);
                        long done = System.nanoTime();
                        searchE2e.add((done - scheduledStart) / 1_000_000.0);
                        searchSvc.add((done - tSvc) / 1_000_000.0);
                      } catch (RuntimeException ex) {
                        searchErrors.incrementAndGet();
                      }
                    }
                    int think =
                        minThinkMs >= maxThinkMs
                            ? minThinkMs
                            : rng.nextInt(minThinkMs, maxThinkMs + 1);
                    scheduledStart = System.nanoTime() + think * 1_000_000L;
                    if (scheduledStart >= deadline || !sleepUntil(scheduledStart)) {
                      return;
                    }
                  }
                }));
      }
      ready.await();
      long tb = System.nanoTime();
      startAndDeadline[0] = tb;
      startAndDeadline[1] = tb + durationNanos;
      startGate.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
      double wallSec = (System.nanoTime() - tb) / 1_000_000_000.0;
      long total = totalIssued.sum();
      int totalErrors = searchErrors.get() + detailErrors.get();
      KuzuSearchCache.CacheStats stats = cache.stats();
      long searchTotal = stats.localHits() + stats.singleflightCoalesced() + stats.backendLoads();
      double cacheHitPct = searchTotal > 0 ? 100.0 * stats.localHits() / searchTotal : 0.0;
      double coalescePct =
          searchTotal > 0 ? 100.0 * stats.singleflightCoalesced() / searchTotal : 0.0;
      printPercentiles("BENCH_" + label + "_SEARCH_E2E", searchE2e);
      printPercentiles("BENCH_" + label + "_SEARCH_SVC", searchSvc);
      printPercentiles("BENCH_" + label + "_DETAIL_E2E", detailE2e);
      printPercentiles("BENCH_" + label + "_DETAIL_SVC", detailSvc);
      System.out.printf(
          "BENCH_%s_SUMMARY vus=%d requests=%d ok=%d searchErr=%d detailErr=%d errorRate=%.4f%% wallSec=%.2f rps=%.1f localHits=%d singleflight=%d backendLoads=%d l1HitPct=%.2f%% coalescePct=%.2f%%%n",
          label,
          vus,
          total,
          total - totalErrors,
          searchErrors.get(),
          detailErrors.get(),
          100.0 * totalErrors / Math.max(1L, total),
          wallSec,
          (total - totalErrors) / Math.max(wallSec, 0.001),
          stats.localHits(),
          stats.singleflightCoalesced(),
          stats.backendLoads(),
          cacheHitPct,
          coalescePct);
    } catch (Exception ex) {
      throw new IOException(label + " realistic scale benchmark failed", ex);
    }
  }

  private static void runScaleTsunamiBurst(
      String label,
      KuzuSnapshots snapshots,
      BarrierSnapshot barrier,
      String snapId,
      String[] hotTerms,
      String[] tailModifiers,
      int vus,
      double tailRatio)
      throws IOException {
    // 使用全新空缓存并从 burstStart 统一计入排队与执行耗时，消除 Coordinated Omission
    KuzuSearchCache coldCache =
        new KuzuSearchCache(snapshots, new ObjectMapper(), null, 2048, Duration.ofSeconds(60));
    List<Double> e2eLatencies = java.util.Collections.synchronizedList(new ArrayList<>(vus));
    List<Double> svcLatencies = java.util.Collections.synchronizedList(new ArrayList<>(vus));
    AtomicInteger errors = new AtomicInteger();
    AtomicLong uniqueTailSeq = new AtomicLong();
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch ready = new CountDownLatch(vus);
    long[] burstStartHolder = new long[1];
    int tailThreshold = (int) Math.round(tailRatio * 100.0);

    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> futures = new ArrayList<>(vus);
      for (int v = 0; v < vus; v++) {
        final int idx = v;
        final KuzuSearchQuery q =
            (tailThreshold > 0 && (idx % 100) < tailThreshold)
                ? buildUniqueTailQuery(uniqueTailSeq.getAndIncrement(), hotTerms, tailModifiers)
                : new KuzuSearchQuery(
                    hotTerms[idx % (tailThreshold > 0 ? 40 : hotTerms.length)],
                    "REAL",
                    null,
                    null,
                    null,
                    20);
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    startGate.await();
                  } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  long burstStart = burstStartHolder[0];
                  long tSvc = System.nanoTime();
                  try {
                    coldCache.searchWithMode(barrier, snapId, q, null);
                    long done = System.nanoTime();
                    e2eLatencies.add((done - burstStart) / 1_000_000.0);
                    svcLatencies.add((done - tSvc) / 1_000_000.0);
                  } catch (RuntimeException ex) {
                    errors.incrementAndGet();
                  }
                }));
      }
      ready.await();
      long tb = System.nanoTime();
      burstStartHolder[0] = tb;
      startGate.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
      double wallSec = (System.nanoTime() - tb) / 1_000_000_000.0;
      KuzuSearchCache.CacheStats stats = coldCache.stats();
      printPercentiles("BENCH_" + label + "_E2E", e2eLatencies);
      printPercentiles("BENCH_" + label + "_SVC", svcLatencies);
      System.out.printf(
          "BENCH_%s_SUMMARY vus=%d requests=%d ok=%d errors=%d errorRate=%.4f%% wallSec=%.2f rps=%.1f localHits=%d singleflight=%d backendLoads=%d%n",
          label,
          vus,
          vus,
          vus - errors.get(),
          errors.get(),
          100.0 * errors.get() / Math.max(1, vus),
          wallSec,
          (vus - errors.get()) / Math.max(wallSec, 0.001),
          stats.localHits(),
          stats.singleflightCoalesced(),
          stats.backendLoads());
    } catch (Exception ex) {
      throw new IOException(label + " tsunami burst benchmark failed", ex);
    }
  }

  private static KuzuSearchQuery buildUniqueTailQuery(
      long seq, String[] hotTerms, String[] tailModifiers) {
    int termIdx = (int) (seq % hotTerms.length);
    long q1 = seq / hotTerms.length;
    int modIdx = (int) (q1 % tailModifiers.length);
    long q2 = q1 / tailModifiers.length;
    int yearFrom = 1995 + (int) (q2 % 25);
    long q3 = q2 / 25;
    int span = 1 + (int) (q3 % 6);
    int yearTo = Math.min(2025, yearFrom + span);
    return new KuzuSearchQuery(
        hotTerms[termIdx] + " " + tailModifiers[modIdx],
        "REAL",
        null,
        null,
        null,
        yearFrom,
        yearTo,
        20);
  }

  private static double[] buildZipfCdf(int n, double exponent) {
    double[] cdf = new double[n];
    double sum = 0.0;
    for (int i = 0; i < n; i++) {
      sum += 1.0 / Math.pow(i + 1.0, exponent);
      cdf[i] = sum;
    }
    for (int i = 0; i < n; i++) {
      cdf[i] /= sum;
    }
    cdf[n - 1] = 1.0;
    return cdf;
  }

  private static int sampleZipf(double[] cdf, double u) {
    int lo = 0;
    int hi = cdf.length - 1;
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (cdf[mid] < u) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  private static boolean sleepUntil(long targetNanos) {
    long remainingMs = (targetNanos - System.nanoTime()) / 1_000_000L;
    if (remainingMs <= 0L) {
      return System.nanoTime() < targetNanos;
    }
    try {
      Thread.sleep(remainingMs);
      return true;
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static void runMixedLoad(
      String label,
      KuzuSnapshots snapshots,
      Version version,
      String snapId,
      String[] diverseQueries,
      String sampleWork,
      String citedWork,
      int vus,
      int totalRequests)
      throws IOException {
    ExecutorService pool = Executors.newFixedThreadPool(vus);
    List<Double> searchLatencies = java.util.Collections.synchronizedList(new ArrayList<>());
    List<Double> detailLatencies = java.util.Collections.synchronizedList(new ArrayList<>());
    java.util.concurrent.atomic.AtomicInteger errors =
        new java.util.concurrent.atomic.AtomicInteger();
    try {
      List<Callable<Void>> tasks = new ArrayList<>(totalRequests);
      for (int i = 0; i < totalRequests; i++) {
        final int idx = i;
        if (idx % 5 == 4 && sampleWork != null) {
          final String targetId = (idx % 10 == 4 && citedWork != null) ? citedWork : sampleWork;
          tasks.add(
              () -> {
                long t0 = System.nanoTime();
                try {
                  snapshots.readFastSession(
                      version.generation(),
                      version.revision(),
                      snapId,
                      session ->
                          KuzuWorkLookup.find(
                              session.connection(),
                              targetId,
                              "REAL",
                              version.revision(),
                              session.capabilities()));
                  detailLatencies.add((System.nanoTime() - t0) / 1_000_000.0);
                } catch (RuntimeException ex) {
                  errors.incrementAndGet();
                }
                return null;
              });
        } else {
          final String kw = diverseQueries[idx % diverseQueries.length];
          final boolean withYear = (idx % 3 == 0);
          tasks.add(
              () -> {
                long t0 = System.nanoTime();
                try {
                  var q =
                      withYear
                          ? new KuzuSearchQuery(kw, "REAL", null, null, null, 2018, 2025, 20)
                          : new KuzuSearchQuery(kw, "REAL", null, null, null, 20);
                  snapshots.searchWithMode(
                      version.generation(), version.revision(), snapId, q, null, 21);
                  searchLatencies.add((System.nanoTime() - t0) / 1_000_000.0);
                } catch (RuntimeException ex) {
                  errors.incrementAndGet();
                }
                return null;
              });
        }
      }
      long tb = System.nanoTime();
      for (Future<Void> f : pool.invokeAll(tasks)) {
        f.get();
      }
      double wallSec = (System.nanoTime() - tb) / 1_000_000_000.0;
      double rps = totalRequests / Math.max(wallSec, 0.001);
      printPercentiles("BENCH_" + label + "_LUCENE_SEARCH", searchLatencies);
      printPercentiles("BENCH_" + label + "_KUZU_DETAIL", detailLatencies);
      System.out.printf(
          "BENCH_%s_SUMMARY vus=%d requests=%d errors=%d errorRate=%.4f%% wallSec=%.2f rps=%.1f%n",
          label,
          vus,
          totalRequests,
          errors.get(),
          100.0 * errors.get() / totalRequests,
          wallSec,
          rps);
    } catch (Exception ex) {
      throw new IOException(label + " mixed benchmark failed", ex);
    } finally {
      pool.shutdownNow();
    }
  }

  private static void printPercentiles(String label, List<Double> samples) {
    if (samples.isEmpty()) {
      System.out.printf("%s count=0%n", label);
      return;
    }
    List<Double> sorted = new ArrayList<>(samples);
    sorted.sort(Double::compareTo);
    System.out.printf(
        "%s count=%d p50=%.2f p95=%.2f p99=%.2f max=%.2f%n",
        label,
        sorted.size(),
        percentile(sorted, 0.50),
        percentile(sorted, 0.95),
        percentile(sorted, 0.99),
        sorted.getLast());
  }

  private static double percentile(List<Double> sorted, double q) {
    int idx = (int) Math.ceil(q * sorted.size()) - 1;
    idx = Math.max(0, Math.min(sorted.size() - 1, idx));
    return sorted.get(idx);
  }

  private static void logProcessMemory(String stage) {
    Path procStatus = Path.of("/proc/self/status");
    if (!Files.isReadable(procStatus)) {
      return;
    }
    try {
      String rss = "?";
      String hwm = "?";
      for (String line : Files.readAllLines(procStatus)) {
        if (line.startsWith("VmRSS:")) {
          rss = line.substring(6).strip();
        } else if (line.startsWith("VmHWM:")) {
          hwm = line.substring(6).strip();
        }
      }
      System.out.printf("BENCH_MEM[%s] VmRSS=%s VmHWM=%s%n", stage, rss, hwm);
    } catch (IOException ignored) {
      // Best-effort diagnostics on Linux.
    }
  }

  static Path snapshotDirectory(Path root, String id) {
    if (!UUID.fromString(id).toString().equals(id)) {
      throw new IllegalArgumentException("Invalid snapshot id");
    }
    return root.resolve(id);
  }

  static Database open(Path directory, long bufferBytes, boolean readOnly) {
    Path file = directory.resolve(DATABASE);
    if (!Files.isRegularFile(file)) {
      throw new IllegalStateException("Missing LadybugDB snapshot: " + file);
    }
    return openDatabase(file, bufferBytes, readOnly);
  }

  private static Database create(Path directory, long bufferBytes) {
    return openDatabase(directory.resolve(DATABASE), bufferBytes, false);
  }

  private static Database openDatabase(Path file, long bufferBytes, boolean readOnly) {
    var config = new SystemConfig();
    config.bufferPoolSize = bufferBytes;
    config.readOnly = readOnly;
    var database = new Database(file.toAbsolutePath().toString(), config);
    try (var connection = new Connection(database)) {
      loadExtension(connection, "fts");
      loadExtension(connection, "vector");
      return database;
    } catch (RuntimeException | LinkageError ex) {
      database.close();
      throw ex;
    }
  }

  private static void loadExtension(Connection connection, String extension) {
    String directory = System.getenv("CN_LADYBUG_EXTENSION_DIR");
    if (directory == null || directory.isBlank()) {
      KuzuCypher.run(connection, "LOAD " + extension);
    } else {
      Path file = Path.of(directory).resolve("lib" + extension + ".lbug_extension");
      KuzuCypher.run(connection, "LOAD EXTENSION " + KuzuCypher.fileLiteral(file));
    }
  }

  static Version readVersion(Connection connection) {
    try (var result =
        connection.query(
            "MATCH (m:ProjectionMeta {id: '" + META_KEY + "'}) RETURN m.generation, m.revision")) {
      KuzuCypher.check(result);
      if (result.getNumTuples() != 1) {
        throw new IllegalStateException("Missing Kuzu projection version");
      }
      try (var row = result.getNext();
          var generation = row.getValue(0);
          var revision = row.getValue(1)) {
        return new Version(generation.getValue(), revision.getValue());
      }
    }
  }

  static SnapshotCapabilities readCapabilities(Connection connection) {
    Set<String> cols = new HashSet<>();
    try (var columns = connection.query("CALL TABLE_INFO('ProjectionMeta') RETURN name")) {
      KuzuCypher.check(columns);
      while (columns.hasNext()) {
        try (var row = columns.getNext();
            var name = row.getValue(0)) {
          cols.add(name.getValue());
        }
      }
    }
    boolean hasScopesCol = cols.contains("graph_scopes");
    boolean hasYearsCol = cols.contains("year_indexed");
    boolean hasCitationsCol = cols.contains("citations_indexed");
    boolean hasFullTextCol = cols.contains("full_text_indexed");

    boolean graphScopes = false;
    boolean searchYears = false;
    boolean citations = false;
    boolean fullText = false;
    List<String> selects = new ArrayList<>();
    if (hasScopesCol) {
      selects.add("m.graph_scopes");
    }
    if (hasYearsCol) {
      selects.add("m.year_indexed");
    }
    if (hasCitationsCol) {
      selects.add("m.citations_indexed");
    }
    if (hasFullTextCol) {
      selects.add("m.full_text_indexed");
    }
    if (!selects.isEmpty()) {
      try (var result =
          connection.query(
              "MATCH (m:ProjectionMeta {id:'public'}) RETURN " + String.join(", ", selects))) {
        KuzuCypher.check(result);
        if (result.hasNext()) {
          try (var row = result.getNext()) {
            int idx = 0;
            if (hasScopesCol) {
              try (var v = row.getValue(idx++)) {
                graphScopes = Boolean.TRUE.equals(v.getValue());
              }
            }
            if (hasYearsCol) {
              try (var v = row.getValue(idx++)) {
                searchYears = Boolean.TRUE.equals(v.getValue());
              }
            }
            if (hasCitationsCol) {
              try (var v = row.getValue(idx++)) {
                citations = Boolean.TRUE.equals(v.getValue());
              }
            }
            if (hasFullTextCol) {
              try (var v = row.getValue(idx)) {
                fullText = Boolean.TRUE.equals(v.getValue());
              }
            }
          }
        }
      }
    }
    boolean allReal = isAllReal(connection);
    return new SnapshotCapabilities(graphScopes, searchYears, citations, fullText, allReal);
  }

  static boolean isAllReal(Connection connection) {
    try (var result =
        connection.query("MATCH (w:Work) WHERE w.nature <> 'REAL' RETURN 1 LIMIT 1")) {
      KuzuCypher.check(result);
      return !result.hasNext();
    }
  }

  static boolean hasGraphScopes(Connection connection) {
    try (var columns =
        connection.query(
            "CALL TABLE_INFO('ProjectionMeta') WHERE name = 'graph_scopes' RETURN name")) {
      KuzuCypher.check(columns);
      if (!columns.hasNext()) {
        return false;
      }
    }
    try (var result =
            connection.query("MATCH (m:ProjectionMeta {id:'public'}) RETURN m.graph_scopes");
        var row = result.getNext();
        var value = row.getValue(0)) {
      return Boolean.TRUE.equals(value.getValue());
    }
  }

  static boolean hasSearchYears(Connection connection) {
    return hasMetaFlag(connection, "year_indexed");
  }

  static boolean hasCitations(Connection connection) {
    return hasMetaFlag(connection, "citations_indexed");
  }

  static boolean hasFullText(Connection connection) {
    return hasMetaFlag(connection, "full_text_indexed");
  }

  private static boolean hasMetaFlag(Connection connection, String column) {
    try (var columns =
        connection.query(
            "CALL TABLE_INFO('ProjectionMeta') WHERE name = '" + column + "' RETURN name")) {
      KuzuCypher.check(columns);
      if (!columns.hasNext()) {
        return false;
      }
    }
    try (var result =
        connection.query("MATCH (m:ProjectionMeta {id:'public'}) RETURN m." + column)) {
      KuzuCypher.check(result);
      try (var row = result.getNext();
          var value = row.getValue(0)) {
        return Boolean.TRUE.equals(value.getValue());
      }
    }
  }

  private static String ftsIndexColumns() {
    String spec = System.getProperty("kuzu.fts.columns", "title,abstract_text").strip();
    return switch (spec) {
      case "title" -> "'title'";
      case "title,abstract_text" -> "'title','abstract_text'";
      default ->
          throw new IllegalArgumentException(
              "Unsupported kuzu.fts.columns (allowed: title or title,abstract_text): " + spec);
    };
  }

  private static boolean vectorCacheEmbeddings() {
    return Boolean.parseBoolean(System.getProperty("kuzu.vector.cacheEmbeddings", "false"));
  }

  private static void logPhase(String phase, long startNanos) {
    double seconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
    System.err.printf("[KuzuSnapshotBuilder] %s completed in %.2fs%n", phase, seconds);
  }

  private static void copy(Connection connection, Path input, String table, String file)
      throws IOException {
    try (var paths = Files.list(input.resolve(file))) {
      String shards =
          paths
              .filter(path -> path.getFileName().toString().matches("part-[0-9]+\\.parquet"))
              .filter(Files::isRegularFile)
              .sorted()
              .map(KuzuCypher::fileLiteral)
              .collect(Collectors.joining(", "));
      if (shards.isEmpty()) {
        throw new IOException("Missing Parquet shards for " + table);
      }
      KuzuCypher.run(connection, "COPY " + table + " FROM [" + shards + "]");
    }
  }

  private static void reconcile(Connection connection, Manifest manifest) {
    if (KuzuCypher.count(connection, "MATCH (:Work)") != manifest.works()
        || KuzuCypher.count(connection, "MATCH (:Scholar)") != manifest.scholars()
        || KuzuCypher.count(connection, "MATCH (:Scholar)-[:Authored]->(:Work)")
            != manifest.authorships()) {
      throw new IllegalStateException("Kuzu snapshot counts differ from the export manifest");
    }
    if (manifest.citations() != null
        && KuzuCypher.count(connection, "MATCH (:Work)-[:Cites]->(:Work)")
            != manifest.citations()) {
      throw new IllegalStateException("Kuzu citation edge counts differ from the export manifest");
    }
  }

  private static void buildEmbeddings(
      Connection connection,
      Path input,
      Embeddings embeddings,
      long revision,
      boolean cacheEmbeddings)
      throws IOException {
    KuzuCypher.run(
        connection,
        "CREATE NODE TABLE WorkEmbedding(id STRING PRIMARY KEY, embedding FLOAT["
            + embeddings.dimension()
            + "])");
    copy(connection, input, "WorkEmbedding", "embeddings");
    long eligible =
        KuzuCypher.count(
            connection,
            "MATCH (e:WorkEmbedding), (w:Work)"
                + " WHERE w.id = e.id AND w.kind = 'PAPER' AND e.embedding IS NOT NULL");
    if (eligible != embeddings.count()
        || KuzuCypher.count(connection, "MATCH (:WorkEmbedding)") != embeddings.count()) {
      throw new IllegalStateException(
          "Kuzu embedding rows differ from eligible papers or manifest");
    }
    KuzuCypher.run(
        connection,
        "CALL CREATE_VECTOR_INDEX('WorkEmbedding','"
            + KuzuVectorIndex.INDEX
            + "','embedding', cache_embeddings := "
            + cacheEmbeddings
            + ")");
    KuzuCypher.run(
        connection,
        "CREATE NODE TABLE EmbeddingMeta(id STRING PRIMARY KEY, model STRING, dim INT64, revision"
            + " INT64)");
    KuzuCypher.run(
        connection,
        "CREATE (:EmbeddingMeta {id:'public', model:"
            + KuzuCypher.quote(embeddings.model())
            + ", dim:"
            + embeddings.dimension()
            + ", revision:"
            + revision
            + "})");
  }

  record SnapshotCapabilities(
      boolean graphScopes,
      boolean searchYears,
      boolean citations,
      boolean fullText,
      boolean allReal) {
    SnapshotCapabilities withAllReal(boolean nextAllReal) {
      return new SnapshotCapabilities(graphScopes, searchYears, citations, fullText, nextAllReal);
    }
  }

  record Version(String generation, long revision) {
    Version {
      if (generation == null || generation.isBlank() || revision < 0) {
        throw new IllegalArgumentException("Invalid snapshot version");
      }
    }
  }

  private record Manifest(
      String generation,
      long revision,
      long works,
      long scholars,
      long authorships,
      boolean scopeColumns,
      boolean yearColumn,
      boolean fullTextColumn,
      Long citations,
      Embeddings embeddings) {
    static Manifest read(Path path) throws IOException {
      Properties properties = new Properties();
      try (var reader = Files.newBufferedReader(path)) {
        properties.load(reader);
      }
      Version version =
          new Version(properties.getProperty("generation"), number(properties, "revision"));
      Long citations = properties.containsKey("citations") ? number(properties, "citations") : null;
      return new Manifest(
          version.generation(),
          version.revision(),
          number(properties, "works"),
          number(properties, "scholars"),
          number(properties, "authorships"),
          Boolean.parseBoolean(properties.getProperty("scope_columns")),
          Boolean.parseBoolean(properties.getProperty("year_column")),
          Boolean.parseBoolean(properties.getProperty("full_text_column")),
          citations,
          Embeddings.read(properties));
    }

    private static long number(Properties properties, String key) {
      long value = Long.parseLong(properties.getProperty(key));
      if (value < 0) {
        throw new IllegalArgumentException(key + " must be nonnegative");
      }
      return value;
    }
  }

  private record Embeddings(String model, int dimension, long count) {

    static Embeddings read(Properties properties) {
      String model = properties.getProperty("embedding_model");
      if (model == null
          && !properties.containsKey("embedding_dimension")
          && !properties.containsKey("embeddings")) {
        return null;
      }
      long dimension = Manifest.number(properties, "embedding_dimension");
      long count = Manifest.number(properties, "embeddings");
      if (model == null
          || !model.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,79}")
          || dimension < 1
          || dimension > KuzuVectorIndex.MAX_DIMENSION
          || count == 0) {
        throw new IllegalArgumentException("Invalid Kuzu embedding metadata");
      }
      return new Embeddings(model, (int) dimension, count);
    }
  }
}
