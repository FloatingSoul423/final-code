package com.cognitanexus.query.kuzu;

import com.kuzudb.Connection;
import com.kuzudb.Database;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.Collectors;

/** 从同一发布版本的 Parquet 重建可独立打开的 Query 快照。 */
public final class KuzuSnapshotBuilder {

  static final String DATABASE = "projection.kuzu";
  static final String ACTIVE = "active";
  static final String META_KEY = "public";
  static final String FTS_INDEX = "work_text";

  private KuzuSnapshotBuilder() {}

  public static void main(String[] args) throws IOException {
    boolean building = args.length > 0 && "build".equals(args[0]);
    boolean publishing = args.length > 0 && "publish".equals(args[0]);
    boolean benchmarking = args.length > 0 && "bench".equals(args[0]);
    if (!(building && (args.length == 4 || args.length == 5))
        && !(publishing && args.length == 4)
        && !(benchmarking && args.length == 3)) {
      throw new IllegalArgumentException(
          "Usage: build <snapshot-root> <parquet-directory> <buffer-mib> [threads] or "
              + "publish <snapshot-root> <snapshot-id> <buffer-mib> or "
              + "bench <snapshot-root> <buffer-mib>");
    }
    Path root = Path.of(args[1]);
    long buffer =
        Math.multiplyExact(Long.parseLong(benchmarking ? args[2] : args[3]), 1024L * 1024L);
    if (buffer <= 0) {
      throw new IllegalArgumentException("buffer-mib must be positive");
    }
    if (building) {
      int threads = args.length == 5 ? Integer.parseInt(args[4]) : 1;
      if (threads < 1) {
        throw new IllegalArgumentException("threads must be positive");
      }
      System.out.println(build(root, Path.of(args[2]), buffer, threads));
    } else if (publishing) {
      publish(root, args[2], buffer);
    } else {
      bench(root, buffer);
    }
  }

  static String build(Path root, Path input, long bufferBytes) throws IOException {
    return build(root, input, bufferBytes, 1);
  }

  private static String build(Path root, Path input, long bufferBytes, int threads)
      throws IOException {
    Manifest manifest = Manifest.read(input.resolve("manifest.properties"));
    Files.createDirectories(root);
    String id = UUID.randomUUID().toString();
    Path directory = Files.createDirectory(root.resolve(id));
    try (var database = open(directory, bufferBytes, false);
        var connection = new Connection(database)) {
      connection.setMaxNumThreadForExec(threads);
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
      long t7 = System.nanoTime();
      KuzuCypher.run(connection, "CHECKPOINT");
      logPhase("CHECKPOINT", t7);
      logPhase("TOTAL_BUILD", t0);
    }
    return id;
  }

  static void publish(Path root, String id, long bufferBytes) throws IOException {
    // 先独立验证已关闭的快照，再写指针。失败目录留给运维核查，不影响当前活动版本。
    try (var database = open(snapshotDirectory(root, id), bufferBytes, true);
        var connection = new Connection(database)) {
      readVersion(connection);
      KuzuCypher.run(
          connection,
          "CALL QUERY_FTS_INDEX('Work','" + FTS_INDEX + "','verification') RETURN node.id LIMIT 1");
      KuzuVectorIndex.verify(connection);
    }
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

  static void bench(Path root, long bufferBytes) throws IOException {
    String id = Files.readString(root.resolve(ACTIVE)).strip();
    try (var database = open(snapshotDirectory(root, id), bufferBytes, true);
        var connection = new Connection(database)) {
      connection.setMaxNumThreadForExec(1);
      Version version = readVersion(connection);
      long works = KuzuCypher.count(connection, "MATCH (:Work)");
      long scholars = KuzuCypher.count(connection, "MATCH (:Scholar)");
      long authorships = KuzuCypher.count(connection, "MATCH (:Scholar)-[:Authored]->(:Work)");
      long citations =
          hasCitations(connection)
              ? KuzuCypher.count(connection, "MATCH (:Work)-[:Cites]->(:Work)")
              : -1L;
      System.out.printf(
          "BENCH_COUNTS snapshot=%s generation=%s revision=%d works=%d scholars=%d authorships=%d citations=%d%n",
          id, version.generation(), version.revision(), works, scholars, authorships, citations);

      String[] keywords = {
        "neural network", "graph database", "quantum", "machine learning", "cancer"
      };
      for (String kw : keywords) {
        long t0 = System.nanoTime();
        int hits = 0;
        try (var res =
            connection.query(
                "CALL QUERY_FTS_INDEX('Work','"
                    + FTS_INDEX
                    + "',"
                    + KuzuCypher.quote(kw)
                    + ") RETURN node.id, score ORDER BY score DESC, node.id ASC LIMIT 20")) {
          KuzuCypher.check(res);
          while (res.hasNext()) {
            res.getNext().close();
            hits++;
          }
        }
        double ms = (System.nanoTime() - t0) / 1_000_000.0;
        System.out.printf("BENCH_BM25 kw=\"%s\" hits=%d ms=%.2f%n", kw, hits, ms);
      }

      long ty = System.nanoTime();
      int yearHits = 0;
      try (var res =
          connection.query(
              "CALL QUERY_FTS_INDEX('Work','"
                  + FTS_INDEX
                  + "','machine learning') WHERE node.publication_year >= 2020 AND node.publication_year <= 2025 "
                  + "RETURN node.id, score ORDER BY score DESC, node.id ASC LIMIT 20")) {
        KuzuCypher.check(res);
        while (res.hasNext()) {
          res.getNext().close();
          yearHits++;
        }
      }
      System.out.printf(
          "BENCH_BM25_YEAR hits=%d ms=%.2f%n", yearHits, (System.nanoTime() - ty) / 1_000_000.0);

      String sampleWork = null;
      try (var res = connection.query("MATCH (w:Work) RETURN w.id LIMIT 1")) {
        KuzuCypher.check(res);
        if (res.hasNext()) {
          try (var row = res.getNext();
              var v = row.getValue(0)) {
            sampleWork = v.getValue();
          }
        }
      }
      if (sampleWork != null) {
        long tl = System.nanoTime();
        try (var res =
            connection.query(
                "MATCH (w:Work {id:"
                    + KuzuCypher.quote(sampleWork)
                    + "}) RETURN w.title, w.publication_year")) {
          KuzuCypher.check(res);
          while (res.hasNext()) {
            res.getNext().close();
          }
        }
        System.out.printf(
            "BENCH_ID_LOOKUP id=%s ms=%.2f%n", sampleWork, (System.nanoTime() - tl) / 1_000_000.0);
      }

      if (hasCitations(connection)) {
        String citedWork = null;
        try (var res = connection.query("MATCH (:Work)-[:Cites]->(w:Work) RETURN w.id LIMIT 1")) {
          KuzuCypher.check(res);
          if (res.hasNext()) {
            try (var row = res.getNext();
                var v = row.getValue(0)) {
              citedWork = v.getValue();
            }
          }
        }
        if (citedWork != null) {
          long tc = System.nanoTime();
          var citRes =
              KuzuCitationIndex.query(
                  connection,
                  version.revision(),
                  new KuzuCitationIndex.Request(
                      citedWork, KuzuCitationIndex.Direction.BOTH, 2, 10, "REAL"));
          System.out.printf(
              "BENCH_CITATION_TOPK id=%s nodes=%d edges=%d ms=%.2f%n",
              citedWork,
              citRes.nodes().size(),
              citRes.edges().size(),
              (System.nanoTime() - tc) / 1_000_000.0);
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
      if (s1 != null && s2 != null) {
        long ts = System.nanoTime();
        var sp =
            KuzuNativeShortestPath.tryFind(
                connection,
                s1,
                s2,
                com.cognitanexus.query.graph.domain.GraphFilterCriteria.realOnly());
        System.out.printf(
            "BENCH_NATIVE_SHORTEST from=%s to=%s reachable=%s hops=%s ms=%.2f%n",
            s1,
            s2,
            sp.map(r -> Boolean.toString(r.reachable())).orElse("fallback"),
            sp.map(r -> String.valueOf(r.hops())).orElse("-"),
            (System.nanoTime() - ts) / 1_000_000.0);
      }
    }
  }

  static Path snapshotDirectory(Path root, String id) {
    if (!UUID.fromString(id).toString().equals(id)) {
      throw new IllegalArgumentException("Invalid snapshot id");
    }
    return root.resolve(id);
  }

  static Database open(Path directory, long bufferBytes, boolean readOnly) {
    return new Database(
        directory.resolve(DATABASE).toAbsolutePath().toString(),
        bufferBytes,
        true,
        readOnly,
        0,
        true,
        -1);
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
