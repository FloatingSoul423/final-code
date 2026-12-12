package com.cognitanexus.query.kuzu;

import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.ladybugdb.Connection;
import com.ladybugdb.Database;
import com.ladybugdb.LbugList;
import com.ladybugdb.Value;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.en.PorterStemFilter;
import org.apache.lucene.analysis.standard.StandardTokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.IndexableField;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.TieredMergePolicy;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.SearcherFactory;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TopScoreDocCollectorManager;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 伴生嵌入式 Apache Lucene 10 全文检索索引（ADR-007）。
 *
 * <p>位于同一快照目录 {@code <snapshot-uuid>/lucene/} 下，与 {@code projection.lbug} 共用同一
 * {@code active} 原子指针与 {@code generation + revision} 公开屏障。借助 Block-Max WAND
 * 剪枝与 BKD Tree 年份范围索引，在亿级成果规模下实现毫秒级全文与复合筛选；若目录缺失或版本不符则由上层平滑回退至 Kùzu FTS。
 */
final class LuceneWorkIndex implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(LuceneWorkIndex.class);

  static final String DIRECTORY_NAME = "lucene";
  private static final String SCHEMA_VERSION = "v1";
  private static final String META_SCHEMA = "schema";
  private static final String META_GENERATION = "generation";
  private static final String META_REVISION = "revision";
  private static final String META_WORKS = "works";
  private static final String META_HAS_YEARS = "hasYears";
  private static final String META_HAS_FULL_TEXT = "hasFullText";
  private static final String META_HAS_SCOPES = "hasScopes";

  private static final String FIELD_ID = "id";
  private static final String FIELD_TITLE = "title";
  private static final String FIELD_KIND = "kind";
  private static final String FIELD_NATURE = "nature";
  private static final String FIELD_TOPIC = "topic";
  private static final String FIELD_ORG = "org";
  private static final String FIELD_YEAR = "year";
  private static final String FIELD_FULL_TEXT = "ft";

  private final Directory directory;
  private final Analyzer analyzer;
  private final IndexWriter writer;
  private final SearcherManager searcherManager;
  private final boolean hasYears;
  private final boolean hasFullText;
  private final boolean hasScopes;
  private volatile KuzuSnapshotBuilder.Version version;

  private LuceneWorkIndex(
      Directory directory,
      Analyzer analyzer,
      IndexWriter writer,
      SearcherManager searcherManager,
      KuzuSnapshotBuilder.Version version,
      boolean hasYears,
      boolean hasFullText,
      boolean hasScopes) {
    this.directory = directory;
    this.analyzer = analyzer;
    this.writer = writer;
    this.searcherManager = searcherManager;
    this.version = version;
    this.hasYears = hasYears;
    this.hasFullText = hasFullText;
    this.hasScopes = hasScopes;
  }

  static Path indexDirectory(Path snapshotDirectory) {
    return snapshotDirectory.resolve(DIRECTORY_NAME);
  }

  /**
   * 尝试打开快照目录中的伴生 Lucene 索引，并严格校验提交元数据中的 {@code generation} 与 {@code revision}。
   * 若目录不存在、损坏或版本不一致则返回 {@code null}，由调用方安全回退 Kùzu FTS。
   */
  static LuceneWorkIndex tryOpen(
      Path snapshotDirectory, KuzuSnapshotBuilder.Version expected, boolean writable) {
    Path dir = indexDirectory(snapshotDirectory);
    if (!Files.isDirectory(dir)) {
      return null;
    }
    Directory fsDir = null;
    Analyzer analyzer = null;
    IndexWriter writer = null;
    SearcherManager manager = null;
    try {
      fsDir = FSDirectory.open(dir);
      if (!DirectoryReader.indexExists(fsDir)) {
        fsDir.close();
        return null;
      }
      Map<String, String> userData;
      try (var reader = DirectoryReader.open(fsDir)) {
        userData = reader.getIndexCommit().getUserData();
      }
      CommitMeta meta = CommitMeta.parse(userData);
      if (meta == null || !expected.equals(meta.version())) {
        log.warn(
            "Companion Lucene index version mismatch at {} (expected={}, actual={}), falling back to Kuzu FTS",
            dir,
            expected,
            meta == null ? "missing" : meta.version());
        fsDir.close();
        return null;
      }
      analyzer = new WorkAnalyzer();
      if (writable) {
        IndexWriterConfig config = new IndexWriterConfig(analyzer);
        config.setOpenMode(IndexWriterConfig.OpenMode.APPEND);
        config.setRAMBufferSizeMB(128.0);
        writer = new IndexWriter(fsDir, config);
        manager = new SearcherManager(writer, true, false, new SearcherFactory());
      } else {
        manager = new SearcherManager(fsDir, new SearcherFactory());
      }
      log.info(
          "Opened companion Lucene index at {} (version={}, docs={}, writable={})",
          dir,
          meta.version(),
          meta.works(),
          writable);
      return new LuceneWorkIndex(
          fsDir,
          analyzer,
          writer,
          manager,
          meta.version(),
          meta.hasYears(),
          meta.hasFullText(),
          meta.hasScopes());
    } catch (IOException | RuntimeException ex) {
      log.warn("Could not open companion Lucene index at {}: {}", dir, ex.getMessage());
      closeQuietly(manager);
      closeQuietly(writer);
      closeQuietly(analyzer);
      closeQuietly(fsDir);
      return null;
    }
  }

  static void verify(Path snapshotDirectory, KuzuSnapshotBuilder.Version expected)
      throws IOException {
    Path dir = indexDirectory(snapshotDirectory);
    if (!Files.isDirectory(dir)) {
      return;
    }
    try (Directory fsDir = FSDirectory.open(dir);
        DirectoryReader reader = DirectoryReader.open(fsDir)) {
      CommitMeta meta = CommitMeta.parse(reader.getIndexCommit().getUserData());
      if (meta == null || !expected.equals(meta.version())) {
        throw new IllegalStateException(
            "Companion Lucene index version mismatch: expected " + expected);
      }
      if (reader.numDocs() != meta.works()) {
        throw new IllegalStateException(
            "Companion Lucene index doc count mismatch: reader="
                + reader.numDocs()
                + " manifest="
                + meta.works());
      }
    }
  }

  /**
   * 从已导出的 {@code works/part-*.parquet} 离线并行构建伴生 Lucene 索引，原子落盘至
   * {@code <snapshotDirectory>/lucene/}，全程不修改同目录下的 {@code projection.lbug}。
   */
  static long buildFromParquet(
      Path snapshotDirectory,
      Path parquetDirectory,
      KuzuSnapshotBuilder.Version version,
      long expectedWorks,
      boolean scopeColumns,
      boolean yearColumn,
      boolean fullTextColumn,
      int threads)
      throws IOException {
    List<Path> shards;
    try (var stream = Files.list(parquetDirectory.resolve("works"))) {
      shards =
          stream
              .filter(p -> p.getFileName().toString().matches("part-[0-9]+\\.parquet"))
              .filter(Files::isRegularFile)
              .sorted(Comparator.comparing(p -> p.getFileName().toString()))
              .toList();
    }
    if (shards.isEmpty()) {
      throw new IOException("Missing Parquet shards under " + parquetDirectory.resolve("works"));
    }

    Path targetDir = indexDirectory(snapshotDirectory);
    Path stagingDir = snapshotDirectory.resolve(DIRECTORY_NAME + ".tmp");
    deleteRecursively(stagingDir);
    Files.createDirectories(stagingDir);

    int workerCount = Math.max(1, Math.min(threads, shards.size()));
    long started = System.nanoTime();
    AtomicLong indexedCount = new AtomicLong();
    AtomicLong lastLogged = new AtomicLong();
    AtomicInteger nextShard = new AtomicInteger();

    String projection =
        "id, title, kind, nature"
            + (scopeColumns ? ", topic_ids, organizations" : "")
            + (yearColumn ? ", publication_year" : "")
            + (fullTextColumn ? ", full_text_url_compact" : "");

    boolean succeeded = false;
    try (Directory fsDir = FSDirectory.open(stagingDir);
        Analyzer analyzer = new WorkAnalyzer()) {
      IndexWriterConfig config = new IndexWriterConfig(analyzer);
      config.setOpenMode(IndexWriterConfig.OpenMode.CREATE);
      double ramMb = Double.parseDouble(System.getProperty("lucene.ramBufferMb", "1024"));
      config.setRAMBufferSizeMB(Math.max(64.0, ramMb));
      config.setUseCompoundFile(false);
      TieredMergePolicy mergePolicy = new TieredMergePolicy();
      mergePolicy.setMaxMergedSegmentMB(4096.0);
      config.setMergePolicy(mergePolicy);

      try (IndexWriter writer = new IndexWriter(fsDir, config)) {
        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        List<Future<?>> futures = new ArrayList<>(workerCount);
        try {
          for (int w = 0; w < workerCount; w++) {
            futures.add(
                pool.submit(
                    () -> {
                      try (var db = new Database();
                          var conn = new Connection(db)) {
                        conn.setMaxNumThreadForExec(1);
                        while (true) {
                          int idx = nextShard.getAndIncrement();
                          if (idx >= shards.size()) {
                            break;
                          }
                          indexShard(
                              conn,
                              shards.get(idx),
                              projection,
                              scopeColumns,
                              yearColumn,
                              fullTextColumn,
                              writer,
                              indexedCount,
                              lastLogged,
                              expectedWorks,
                              started);
                        }
                      } catch (IOException ex) {
                        throw new java.io.UncheckedIOException(ex);
                      }
                    }));
          }
          for (Future<?> future : futures) {
            future.get();
          }
        } catch (Exception ex) {
          throw new IOException("Parallel Lucene shard indexing failed", ex);
        } finally {
          pool.shutdownNow();
        }

        long actualDocs = writer.getDocStats().numDocs;
        if (actualDocs != expectedWorks) {
          throw new IllegalStateException(
              "Lucene doc count differs from manifest: actual="
                  + actualDocs
                  + " expected="
                  + expectedWorks);
        }
        int forceMerge = Integer.parseInt(System.getProperty("lucene.forceMergeSegments", "0"));
        if (forceMerge > 0) {
          long tm = System.nanoTime();
          writer.forceMerge(forceMerge);
          System.err.printf(
              "[LuceneWorkIndex] forceMerge(%d) completed in %.2fs%n",
              forceMerge, (System.nanoTime() - tm) / 1e9);
        }
        writer.setLiveCommitData(
            buildCommitData(version, actualDocs, yearColumn, fullTextColumn, scopeColumns)
                .entrySet());
        writer.commit();
        double elapsed = (System.nanoTime() - started) / 1e9;
        System.err.printf(
            "[LuceneWorkIndex] BUILD_LUCENE completed: docs=%d shards=%d threads=%d elapsed=%.2fs (%.0f docs/s)%n",
            actualDocs, shards.size(), workerCount, elapsed, actualDocs / Math.max(elapsed, 0.001));
      }
      succeeded = true;
    } finally {
      if (!succeeded) {
        deleteRecursively(stagingDir);
      }
    }

    Path backupDir = snapshotDirectory.resolve(DIRECTORY_NAME + ".old");
    deleteRecursively(backupDir);
    if (Files.exists(targetDir)) {
      Files.move(targetDir, backupDir, StandardCopyOption.ATOMIC_MOVE);
    }
    try {
      Files.move(stagingDir, targetDir, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException ex) {
      if (Files.exists(backupDir) && Files.notExists(targetDir)) {
        Files.move(backupDir, targetDir, StandardCopyOption.ATOMIC_MOVE);
      }
      throw ex;
    }
    deleteRecursively(backupDir);
    return expectedWorks;
  }

  private static void indexShard(
      Connection conn,
      Path shard,
      String projection,
      boolean scopeColumns,
      boolean yearColumn,
      boolean fullTextColumn,
      IndexWriter writer,
      AtomicLong indexedCount,
      AtomicLong lastLogged,
      long expectedWorks,
      long startedNanos)
      throws IOException {
    String cypher = "LOAD FROM " + KuzuCypher.fileLiteral(shard) + " RETURN " + projection;
    try (var res = conn.query(cypher)) {
      KuzuCypher.check(res);
      while (res.hasNext()) {
        try (var row = res.getNext();
            var idVal = row.getValue(0);
            var titleVal = row.getValue(1);
            var kindVal = row.getValue(2);
            var natureVal = row.getValue(3)) {
          String id = idVal.getValue();
          String title = titleVal.isNull() ? "" : titleVal.getValue();
          String kind = kindVal.isNull() ? "PAPER" : kindVal.getValue();
          String nature = natureVal.isNull() ? "REAL" : natureVal.getValue();
          int col = 4;
          List<String> topics = List.of();
          List<String> orgs = List.of();
          if (scopeColumns) {
            try (var tVal = row.getValue(col++);
                var oVal = row.getValue(col++)) {
              topics = extractStrings(tVal);
              orgs = extractStrings(oVal);
            }
          }
          Integer pubYear = null;
          if (yearColumn) {
            try (var yVal = row.getValue(col++)) {
              if (!yVal.isNull()) {
                Number n = yVal.getValue();
                pubYear = n.intValue();
              }
            }
          }
          String fullTextCompact = null;
          if (fullTextColumn) {
            try (var ftVal = row.getValue(col)) {
              if (!ftVal.isNull()) {
                fullTextCompact = ftVal.getValue();
              }
            }
          }
          writer.addDocument(
              toDocument(id, title, kind, nature, topics, orgs, pubYear, fullTextCompact));
          long done = indexedCount.incrementAndGet();
          long prev = lastLogged.get();
          if (done - prev >= 5_000_000L && lastLogged.compareAndSet(prev, done)) {
            double sec = (System.nanoTime() - startedNanos) / 1e9;
            System.err.printf(
                "[LuceneWorkIndex] progress %d / %d (%.1f%%) in %.1fs (%.0f docs/s)%n",
                done,
                expectedWorks,
                expectedWorks > 0 ? (100.0 * done / expectedWorks) : 0.0,
                sec,
                done / Math.max(sec, 0.001));
          }
        }
      }
    }
  }

  boolean matchesVersion(KuzuSnapshotBuilder.Version expected) {
    return expected.equals(version);
  }

  KuzuSnapshots.SearchHits search(
      KuzuSearchQuery query, KuzuSearchPageService.Cursor cursor, int limit) {
    if ((query.yearFrom() != null || query.yearTo() != null) && !hasYears) {
      throw new BusinessException(ErrorCode.VIEW_UPDATING, "当前索引快照的年份索引尚未发布");
    }
    List<String> terms;
    try {
      terms = tokenize(query.keyword());
    } catch (IOException ex) {
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Lucene 分词失败");
    }
    if (terms.isEmpty()) {
      return new KuzuSnapshots.SearchHits(List.of(), false, List.of());
    }

    boolean multiTerm = terms.size() >= 2;
    boolean tryConjunctive =
        cursor != null && cursor.conjunctive() != null ? cursor.conjunctive() : multiTerm;

    IndexSearcher searcher = null;
    try {
      searcher = searcherManager.acquire();
      KuzuSnapshots.SearchHits outcome =
          executeSearch(searcher, query, terms, cursor, limit, tryConjunctive);
      if (cursor == null && tryConjunctive && outcome.hits().isEmpty()) {
        return executeSearch(searcher, query, terms, null, limit, false);
      }
      return outcome;
    } catch (IOException ex) {
      log.warn("Lucene search failed: {}", ex.getMessage());
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Lucene 检索失败");
    } finally {
      if (searcher != null) {
        try {
          searcherManager.release(searcher);
        } catch (IOException ignored) {
          // Best-effort release.
        }
      }
    }
  }

  private KuzuSnapshots.SearchHits executeSearch(
      IndexSearcher searcher,
      KuzuSearchQuery query,
      List<String> terms,
      KuzuSearchPageService.Cursor cursor,
      int limit,
      boolean conjunctive)
      throws IOException {
    Query luceneQuery = buildQuery(query, terms, conjunctive);
    ScoreDoc after = null;
    boolean legacySeek = false;
    if (cursor != null) {
      if (cursor.luceneDocId() != null) {
        after = new ScoreDoc(cursor.luceneDocId(), (float) cursor.score());
      } else {
        legacySeek = true;
      }
    }
    int fetch = legacySeek ? Math.min(Math.max(limit * 16, 256), 4096) : limit;
    // 设置 totalHitsThreshold = fetch 以开启完整 Block-Max WAND (ScoreMode.TOP_SCORES) 动态剪枝。
    TopScoreDocCollectorManager collector = new TopScoreDocCollectorManager(fetch, after, fetch);
    TopDocs topDocs = searcher.search(luceneQuery, collector);
    if (topDocs.scoreDocs.length == 0) {
      return new KuzuSnapshots.SearchHits(List.of(), conjunctive, List.of());
    }

    var storedFields = searcher.storedFields();
    List<KuzuSnapshots.Hit> hits = new ArrayList<>(Math.min(limit, topDocs.scoreDocs.length));
    List<Integer> docIds = new ArrayList<>(Math.min(limit, topDocs.scoreDocs.length));
    for (ScoreDoc sd : topDocs.scoreDocs) {
      Document doc = storedFields.document(sd.doc);
      String workId = doc.get(FIELD_ID);
      double score = sd.score;
      if (legacySeek
          && !(score < cursor.score()
              || (Double.compare(score, cursor.score()) == 0
                  && workId.compareTo(cursor.workId()) > 0))) {
        continue;
      }
      String title = doc.get(FIELD_TITLE);
      String kind = doc.get(FIELD_KIND);
      String nature = doc.get(FIELD_NATURE);
      Integer pubYear = null;
      if (hasYears) {
        IndexableField yrField = doc.getField(FIELD_YEAR);
        if (yrField != null && yrField.numericValue() != null) {
          pubYear = yrField.numericValue().intValue();
        }
      }
      String fullTextUrl = null;
      if (hasFullText) {
        String compact = doc.get(FIELD_FULL_TEXT);
        if (compact != null) {
          fullTextUrl = KuzuUrlCodec.decodeCompact(compact);
        }
      }
      KuzuUrlCodec.SourceLink source = KuzuUrlCodec.deriveSource(workId);
      hits.add(
          new KuzuSnapshots.Hit(
              workId,
              score,
              title == null ? "" : title,
              kind == null ? "PAPER" : kind,
              nature == null ? "REAL" : nature,
              pubYear,
              fullTextUrl,
              source == null ? null : source.sourceName(),
              source == null ? null : source.sourceUrl()));
      docIds.add(sd.doc);
      if (hits.size() >= limit) {
        break;
      }
    }
    return new KuzuSnapshots.SearchHits(List.copyOf(hits), conjunctive, List.copyOf(docIds));
  }

  synchronized void applyDelta(KuzuDelta batch) throws IOException {
    if (writer == null) {
      throw new IllegalStateException("Companion Lucene index is read-only");
    }
    if (!batch.base().equals(version)) {
      throw new IllegalStateException("Lucene revision mismatch before delta replay");
    }
    for (String workId : batch.affectedWorkIds()) {
      writer.deleteDocuments(new Term(FIELD_ID, workId));
      KuzuDelta.Work work = batch.publicWorks().get(workId);
      if (work != null) {
        writer.addDocument(
            toDocument(
                workId,
                work.title() == null ? "" : work.title(),
                work.kind(),
                work.nature(),
                hasScopes ? work.topics() : List.of(),
                hasScopes ? work.organizations() : List.of(),
                hasYears ? work.publicationYear() : null,
                null));
      }
    }
    long liveDocs = writer.getDocStats().numDocs;
    writer.setLiveCommitData(
        buildCommitData(batch.target(), liveDocs, hasYears, hasFullText, hasScopes).entrySet());
    writer.commit();
    searcherManager.maybeRefreshBlocking();
    this.version = batch.target();
  }

  private static Query buildQuery(KuzuSearchQuery query, List<String> terms, boolean conjunctive) {
    BooleanQuery.Builder root = new BooleanQuery.Builder();
    if (terms.size() == 1) {
      root.add(new TermQuery(new Term(FIELD_TITLE, terms.getFirst())), BooleanClause.Occur.MUST);
    } else if (conjunctive) {
      for (String term : terms) {
        root.add(new TermQuery(new Term(FIELD_TITLE, term)), BooleanClause.Occur.MUST);
      }
    } else {
      BooleanQuery.Builder orGroup = new BooleanQuery.Builder();
      for (String term : terms) {
        orGroup.add(new TermQuery(new Term(FIELD_TITLE, term)), BooleanClause.Occur.SHOULD);
      }
      orGroup.setMinimumNumberShouldMatch(1);
      root.add(orGroup.build(), BooleanClause.Occur.MUST);
    }

    if (!"ALL".equals(query.nature())) {
      root.add(new TermQuery(new Term(FIELD_NATURE, query.nature())), BooleanClause.Occur.FILTER);
    }
    if (query.kind() != null) {
      root.add(new TermQuery(new Term(FIELD_KIND, query.kind())), BooleanClause.Occur.FILTER);
    }
    if (query.topic() != null) {
      root.add(new TermQuery(new Term(FIELD_TOPIC, query.topic())), BooleanClause.Occur.FILTER);
    }
    if (query.organization() != null) {
      root.add(
          new TermQuery(new Term(FIELD_ORG, query.organization())), BooleanClause.Occur.FILTER);
    }
    if (query.yearFrom() != null || query.yearTo() != null) {
      int lo = query.yearFrom() == null ? Integer.MIN_VALUE : query.yearFrom();
      int hi = query.yearTo() == null ? Integer.MAX_VALUE : query.yearTo();
      root.add(IntPoint.newRangeQuery(FIELD_YEAR, lo, hi), BooleanClause.Occur.FILTER);
    }
    return root.build();
  }

  private static Document toDocument(
      String id,
      String title,
      String kind,
      String nature,
      List<String> topics,
      List<String> orgs,
      Integer publicationYear,
      String fullTextCompact) {
    Document doc = new Document();
    doc.add(new StringField(FIELD_ID, id, Field.Store.YES));
    doc.add(new TextField(FIELD_TITLE, title == null ? "" : title, Field.Store.YES));
    doc.add(new StringField(FIELD_KIND, kind == null ? "PAPER" : kind, Field.Store.YES));
    doc.add(new StringField(FIELD_NATURE, nature == null ? "REAL" : nature, Field.Store.YES));
    for (String topic : topics) {
      doc.add(new StringField(FIELD_TOPIC, topic, Field.Store.NO));
    }
    for (String org : orgs) {
      doc.add(new StringField(FIELD_ORG, org, Field.Store.NO));
    }
    if (publicationYear != null) {
      doc.add(new IntPoint(FIELD_YEAR, publicationYear));
      doc.add(new StoredField(FIELD_YEAR, publicationYear));
    }
    if (fullTextCompact != null && !fullTextCompact.isEmpty()) {
      doc.add(new StoredField(FIELD_FULL_TEXT, fullTextCompact));
    }
    return doc;
  }

  private static List<String> tokenize(String text) throws IOException {
    Set<String> unique = new LinkedHashSet<>();
    StandardTokenizer tokenizer = new StandardTokenizer();
    tokenizer.setReader(new StringReader(text));
    try (TokenStream ts = new PorterStemFilter(new LowerCaseFilter(tokenizer))) {
      CharTermAttribute attr = ts.addAttribute(CharTermAttribute.class);
      ts.reset();
      while (ts.incrementToken()) {
        String token = attr.toString();
        if (!token.isEmpty()) {
          unique.add(token);
        }
      }
      ts.end();
    }
    return List.copyOf(unique);
  }

  private static Map<String, String> buildCommitData(
      KuzuSnapshotBuilder.Version version,
      long works,
      boolean hasYears,
      boolean hasFullText,
      boolean hasScopes) {
    Map<String, String> data = new LinkedHashMap<>();
    data.put(META_SCHEMA, SCHEMA_VERSION);
    data.put(META_GENERATION, version.generation());
    data.put(META_REVISION, Long.toString(version.revision()));
    data.put(META_WORKS, Long.toString(works));
    data.put(META_HAS_YEARS, Boolean.toString(hasYears));
    data.put(META_HAS_FULL_TEXT, Boolean.toString(hasFullText));
    data.put(META_HAS_SCOPES, Boolean.toString(hasScopes));
    return data;
  }

  private static List<String> extractStrings(Value listValue) {
    if (listValue == null || listValue.isNull()) {
      return List.of();
    }
    LbugList list = new LbugList(listValue);
    long size = list.getListSize();
    if (size <= 0) {
      return List.of();
    }
    List<String> out = new ArrayList<>((int) size);
    for (long i = 0; i < size; i++) {
      try (var item = list.getListElement(i)) {
        if (!item.isNull()) {
          String s = item.getValue();
          if (s != null && !s.isBlank()) {
            out.add(s);
          }
        }
      }
    }
    return out;
  }

  private static void deleteRecursively(Path path) throws IOException {
    if (Files.notExists(path)) {
      return;
    }
    try (var walk = Files.walk(path)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void closeQuietly(AutoCloseable closeable) {
    if (closeable == null) {
      return;
    }
    try {
      closeable.close();
    } catch (Exception ignored) {
      // Best-effort cleanup.
    }
  }

  @Override
  public void close() {
    closeQuietly(searcherManager);
    closeQuietly(writer);
    closeQuietly(analyzer);
    closeQuietly(directory);
  }

  private record CommitMeta(
      KuzuSnapshotBuilder.Version version,
      long works,
      boolean hasYears,
      boolean hasFullText,
      boolean hasScopes) {
    static CommitMeta parse(Map<String, String> data) {
      if (data == null || !SCHEMA_VERSION.equals(data.get(META_SCHEMA))) {
        return null;
      }
      String gen = data.get(META_GENERATION);
      String rev = data.get(META_REVISION);
      String works = data.get(META_WORKS);
      if (gen == null || gen.isBlank() || rev == null || works == null) {
        return null;
      }
      try {
        return new CommitMeta(
            new KuzuSnapshotBuilder.Version(gen, Long.parseLong(rev)),
            Long.parseLong(works),
            Boolean.parseBoolean(data.get(META_HAS_YEARS)),
            Boolean.parseBoolean(data.get(META_HAS_FULL_TEXT)),
            Boolean.parseBoolean(data.get(META_HAS_SCOPES)));
      } catch (IllegalArgumentException ex) {
        return null;
      }
    }
  }

  private static final class WorkAnalyzer extends Analyzer {
    @Override
    protected TokenStreamComponents createComponents(String fieldName) {
      Tokenizer tokenizer = new StandardTokenizer();
      TokenStream stream = new LowerCaseFilter(tokenizer);
      stream = new PorterStemFilter(stream);
      return new TokenStreamComponents(tokenizer, stream);
    }
  }
}
