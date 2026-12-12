package com.cognitanexus.query.kuzu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cognitanexus.query.graph.application.CollaborationGraphService;
import com.cognitanexus.query.graph.domain.GraphFilterCriteria;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.ladybugdb.Connection;
import com.ladybugdb.Database;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KuzuExtensionsTest {

  private static final long BUFFER = 128 * 1024 * 1024;

  @TempDir Path temporary;

  @Test
  void urlCodecRoundTripsCommonAndLiteralUrlsWithCompression() {
    List<String> urls =
        List.of(
            "https://arxiv.org/pdf/2401.12345.pdf",
            "https://pmc.ncbi.nlm.nih.gov/articles/PMC10987654/pdf/main.pdf",
            "https://www.nature.com/articles/s41586-024-00001-1.pdf",
            "https://doi.org/10.1145/3600000.3600001",
            "https://custom.university.edu/repo/paper.pdf",
            "@weird-literal-without-scheme",
            "");
    int rawBytes = 0;
    int compactBytes = 0;
    for (String url : urls) {
      var encoded = KuzuUrlCodec.encode(url);
      assertThat(KuzuUrlCodec.decode(encoded.prefixId(), encoded.suffix())).isEqualTo(url);
      String compact = KuzuUrlCodec.encodeCompact(url);
      assertThat(KuzuUrlCodec.decodeCompact(compact)).isEqualTo(url);
      rawBytes += url.length();
      compactBytes += compact.length();
    }
    assertThat(compactBytes).isLessThan(rawBytes);
    assertThat(KuzuUrlCodec.encode("https://arxiv.org/pdf/2401.12345.pdf").prefixId()).isEqualTo(1);
    assertThat(KuzuUrlCodec.encodeCompact(null)).isNull();
    assertThat(KuzuUrlCodec.decodeCompact(null)).isNull();
    assertThat(KuzuUrlCodec.deriveSource("OPENALEX:W2013873031"))
        .isEqualTo(new KuzuUrlCodec.SourceLink("OpenAlex", "https://openalex.org/W2013873031"));
    assertThat(KuzuUrlCodec.deriveSource("DOI:10.1145/3600000"))
        .isEqualTo(new KuzuUrlCodec.SourceLink("DOI", "https://doi.org/10.1145/3600000"));
    assertThat(KuzuUrlCodec.deriveSource("ARXIV:2401.12345"))
        .isEqualTo(new KuzuUrlCodec.SourceLink("arXiv", "https://arxiv.org/abs/2401.12345"));
    assertThat(KuzuUrlCodec.deriveSource("w1")).isNull();
  }

  @Test
  void supportsYearFilteringCitationsFacetsOverviewFullTextAndNativeShortestPath()
      throws IOException {
    Path root = temporary.resolve("snapshots");
    Path exportDir = buildFullExport("gen1", 20);
    String snapshotId = KuzuSnapshotBuilder.build(root, exportDir, BUFFER);
    KuzuSnapshotBuilder.publish(root, snapshotId, BUFFER);

    try (var snapshots = new KuzuSnapshots(root, BUFFER, 2000, 2, true)) {
      snapshots.refresh();

      // 1. Year filtering (inclusive bounds, excludes null year)
      var yearQuery = new KuzuSearchQuery("graph", "ALL", null, null, null, 2023, 2024, 10);
      assertThat(snapshots.search("gen1", 20, snapshotId, yearQuery, null, 10))
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactlyInAnyOrder("w1", "w2", "w4");

      var exact2024 = new KuzuSearchQuery("graph", "REAL", null, null, null, 2024, 2024, 10);
      assertThat(snapshots.search("gen1", 20, snapshotId, exact2024, null, 10))
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactly("w2");

      // 2. Compressed full-text URL + rich work lookup (abstract, year, authors, topics, orgs,
      // citations)
      KuzuWorkLookup.Work detail =
          snapshots.read("gen1", 20, conn -> KuzuWorkLookup.find(conn, "w1", "REAL", 20));
      assertThat(detail.fullTextUrl()).isEqualTo("https://arxiv.org/pdf/2301.00001.pdf");
      assertThat(detail.abstractText()).isEqualTo("Abstract about graph indexing.");
      assertThat(detail.publicationYear()).isEqualTo(2023);
      assertThat(detail.authors()).containsExactly("s1", "s2", "s3");
      assertThat(detail.authorCount()).isEqualTo(3L);
      assertThat(detail.authorsTruncated()).isFalse();
      assertThat(detail.topics()).containsExactly("t-graph");
      assertThat(detail.organizations()).containsExactly("Org A");
      assertThat(detail.inSiteCitedCount()).isEqualTo(1L);
      assertThat(detail.inSiteReferenceCount()).isEqualTo(1L);

      // 3. Multi-hop Top-K citations (direction, scope isolation, truncation)
      KuzuCitationIndex.Result outgoing =
          snapshots.read(
              "gen1",
              20,
              conn ->
                  KuzuCitationIndex.query(
                      conn,
                      20,
                      new KuzuCitationIndex.Request(
                          "w2", KuzuCitationIndex.Direction.OUTGOING, 2, 10, "REAL")));
      assertThat(outgoing.nodes())
          .extracting(KuzuCitationIndex.Node::id)
          .containsExactly("w2", "w1", "w3");
      assertThat(outgoing.edges())
          .extracting(e -> e.citingId() + "->" + e.citedId() + "@" + e.hop())
          .containsExactly("w2->w1@1", "w1->w3@2");
      assertThat(outgoing.truncated()).isFalse();

      // REAL scope excludes SIMULATED w4 even though w4 cites w1
      KuzuCitationIndex.Result incomingReal =
          snapshots.read(
              "gen1",
              20,
              conn ->
                  KuzuCitationIndex.query(
                      conn,
                      20,
                      new KuzuCitationIndex.Request(
                          "w1", KuzuCitationIndex.Direction.INCOMING, 1, 10, "REAL")));
      assertThat(incomingReal.nodes())
          .extracting(KuzuCitationIndex.Node::id)
          .containsExactly("w1", "w2");

      KuzuCitationIndex.Result incomingAll =
          snapshots.read(
              "gen1",
              20,
              conn ->
                  KuzuCitationIndex.query(
                      conn,
                      20,
                      new KuzuCitationIndex.Request(
                          "w1", KuzuCitationIndex.Direction.INCOMING, 1, 1, "ALL")));
      assertThat(incomingAll.truncated()).isTrue();
      assertThat(incomingAll.edges()).hasSize(1);

      // 4. Native Kuzu ALL SHORTEST parity with bounded BFS (including lexicographical tie-break)
      snapshots.read(
          "gen1",
          20,
          conn -> {
            var criteria = GraphFilterCriteria.realOnly();
            var nativePath = KuzuNativeShortestPath.tryFind(conn, "s1", "s4", criteria);
            var bfs =
                new CollaborationGraphService(
                        new KuzuCollaborationRepository(conn, 20), 20000, 100000, 1000)
                    .shortestPath("s1", "s4", criteria, 1000);
            assertThat(nativePath).isPresent();
            assertThat(nativePath.get().reachable()).isTrue();
            assertThat(nativePath.get().hops()).isEqualTo(bfs.hops());
            // s1 -> s2 -> s4 ties with s1 -> s3 -> s4; lexicographical winner is s1, s2, s4
            assertThat(nativePath.get().path()).containsExactly("s1", "s2", "s4");
            assertThat(nativePath.get().path()).isEqualTo(bfs.path());
            assertThat(nativePath.get().hopEdges()).hasSize(2);
            return null;
          });

      // 5. Kuzu facets & overview
      KuzuAnalyticsQuery.Facets facets =
          snapshots.read(
              "gen1", 20, conn -> KuzuAnalyticsQuery.facets(conn, "gen1", 20, "REAL", 10));
      assertThat(facets.types())
          .extracting(KuzuAnalyticsQuery.FacetBucket::value)
          .containsExactly("PAPER");
      assertThat(facets.topics())
          .extracting(KuzuAnalyticsQuery.FacetBucket::value)
          .contains("t-graph");
      assertThat(facets.organizations())
          .extracting(KuzuAnalyticsQuery.FacetBucket::value)
          .contains("Org A");

      KuzuAnalyticsQuery.Overview overview =
          snapshots.read("gen1", 20, conn -> KuzuAnalyticsQuery.overview(conn, "gen1", 20, "REAL"));
      assertThat(overview.totalAchievements()).isEqualTo(3);
      assertThat(overview.distinctScholars()).isEqualTo(4);
      assertThat(overview.inSiteCitations()).isEqualTo(2L);

      // 6. Vector index: unchanged revision advances; change without vectors blocks (503);
      //    incremental vector refresh restores availability with updated vectors!
      var vecReq = new KuzuVectorIndex.Request("m1", List.of(1f, 0f, 0f), "REAL", 5);
      var beforeHits = snapshots.read("gen1", 20, conn -> KuzuVectorIndex.search(conn, 20, vecReq));
      assertThat(beforeHits).extracting(KuzuVectorIndex.Hit::id).containsExactly("w1", "w2");

      // Empty work change (e.g., ClaimDecided) advances vector revision cleanly
      snapshots.apply(
          new KuzuDelta(
              new KuzuSnapshotBuilder.Version("gen1", 20),
              new KuzuSnapshotBuilder.Version("gen1", 21),
              List.of(),
              Map.of()));
      var afterClaimHits =
          snapshots.read("gen1", 21, conn -> KuzuVectorIndex.search(conn, 21, vecReq));
      assertThat(afterClaimHits).extracting(KuzuVectorIndex.Hit::id).containsExactly("w1", "w2");

      // Work update without vectors triggers 503 VIEW_UPDATING guard
      snapshots.apply(
          new KuzuDelta(
              new KuzuSnapshotBuilder.Version("gen1", 21),
              new KuzuSnapshotBuilder.Version("gen1", 22),
              List.of("w5"),
              Map.of(
                  "w5",
                  new KuzuDelta.Work(
                      "Graph vector new paper",
                      null,
                      "PAPER",
                      "REAL",
                      2025,
                      List.of("s1"),
                      List.of("t-graph"),
                      List.of("Org A")))));
      assertThatThrownBy(
              () -> snapshots.read("gen1", 22, conn -> KuzuVectorIndex.search(conn, 22, vecReq)))
          .isInstanceOfSatisfying(
              BusinessException.class,
              ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.VIEW_UPDATING));

      // Incremental vector refresh deletes w1 and inserts w5 -> rev 22 becomes searchable again
      int updated =
          snapshots.updateVectors(
              "gen1", 22, "m1", List.of("w1"), Map.of("w5", List.of(0.99f, 0.1f, 0f)));
      assertThat(updated).isEqualTo(2);
      var refreshedHits =
          snapshots.read("gen1", 22, conn -> KuzuVectorIndex.search(conn, 22, vecReq));
      assertThat(refreshedHits).extracting(KuzuVectorIndex.Hit::id).containsExactly("w5", "w2");

      // 7. AD #4: Incremental Cites edge replay (insert + update + withdrawal cleanup)
      snapshots.apply(
          new KuzuDelta(
              new KuzuSnapshotBuilder.Version("gen1", 22),
              new KuzuSnapshotBuilder.Version("gen1", 23),
              List.of("w5"),
              Map.of(
                  "w5",
                  new KuzuDelta.Work(
                      "Graph vector new paper",
                      "Cites w2 incrementally",
                      "PAPER",
                      "REAL",
                      2025,
                      List.of("s1"),
                      List.of("t-graph"),
                      List.of("Org A"))),
              Map.of(),
              List.of(new KuzuDelta.CitationEdge("w5", "w2"))));
      var w5Cites =
          snapshots.read(
              "gen1",
              23,
              conn ->
                  KuzuCitationIndex.query(
                      conn,
                      23,
                      new KuzuCitationIndex.Request(
                          "w5", KuzuCitationIndex.Direction.OUTGOING, 1, 10, "REAL")));
      assertThat(w5Cites.nodes())
          .extracting(KuzuCitationIndex.Node::id)
          .containsExactly("w5", "w2");

      // Withdrawing w2 deletes both outgoing (w2->w1) and incoming (w5->w2) Cites edges cleanly
      snapshots.apply(
          new KuzuDelta(
              new KuzuSnapshotBuilder.Version("gen1", 23),
              new KuzuSnapshotBuilder.Version("gen1", 24),
              List.of("w2"),
              Map.of(),
              Map.of(),
              List.of()));
      var w5AfterWithdraw =
          snapshots.read(
              "gen1",
              24,
              conn ->
                  KuzuCitationIndex.query(
                      conn,
                      24,
                      new KuzuCitationIndex.Request(
                          "w5", KuzuCitationIndex.Direction.OUTGOING, 1, 10, "REAL")));
      assertThat(w5AfterWithdraw.nodes())
          .extracting(KuzuCitationIndex.Node::id)
          .containsExactly("w5");
      assertThat(w5AfterWithdraw.edges()).isEmpty();
    }
  }

  @Test
  void allRealFastPathsMatchExactResultsForOverviewCitationsLookupShortestPathAndVectors()
      throws IOException {
    Path root = temporary.resolve("snapshots-allreal");
    Path dir = Files.createDirectory(temporary.resolve("export-allreal"));
    try (var db = new Database();
        var conn = new Connection(db)) {
      writeShard(
          conn,
          dir,
          "works",
          """
          UNWIND [
            {id:'w1', title:'Graph neural networks', abs:'A', kind:'PAPER', nature:'REAL', topics:['t1'], orgs:['O1'], yr:2023, url:CAST(NULL AS STRING)},
            {id:'w2', title:'Graph citation learning', abs:'B', kind:'PAPER', nature:'REAL', topics:['t1'], orgs:['O1'], yr:2024, url:CAST(NULL AS STRING)},
            {id:'w3', title:'Graph foundations', abs:'C', kind:'PAPER', nature:'REAL', topics:['t2'], orgs:['O2'], yr:2021, url:CAST(NULL AS STRING)}
          ] AS w
          RETURN w.id AS id, w.title AS title, w.abs AS abstract_text, w.kind AS kind, w.nature AS nature,
                 w.topics AS topic_ids, w.orgs AS organizations, CAST(w.yr AS INT32) AS publication_year,
                 w.url AS full_text_url_compact
          """);
      writeShard(conn, dir, "scholars", "UNWIND ['s1','s2','s3'] AS id RETURN id");
      writeShard(
          conn,
          dir,
          "authorships",
          """
          UNWIND [{f:'s1',t:'w1'},{f:'s2',t:'w1'},{f:'s2',t:'w2'},{f:'s3',t:'w2'}] AS a
          RETURN a.f AS from_id, a.t AS to_id
          """);
      writeShard(
          conn,
          dir,
          "citations",
          """
          UNWIND [{f:'w2',t:'w1'},{f:'w1',t:'w3'}] AS c
          RETURN c.f AS from_id, c.t AS to_id
          """);
      writeShard(
          conn,
          dir,
          "embeddings",
          """
          UNWIND [
            {id:'w1', emb:CAST([1.0, 0.0, 0.0] AS FLOAT[3])},
            {id:'w2', emb:CAST([0.0, 1.0, 0.0] AS FLOAT[3])}
          ] AS e
          RETURN e.id AS id, e.emb AS embedding
          """);
    }
    Files.writeString(
        dir.resolve("manifest.properties"),
        """
        generation=realonly
        revision=5
        works=3
        scholars=3
        authorships=4
        citations=2
        scope_columns=true
        year_column=true
        full_text_column=true
        embedding_model=m1
        embedding_dimension=3
        embeddings=2
        """);
    String snapId = KuzuSnapshotBuilder.build(root, dir, BUFFER);
    KuzuSnapshotBuilder.publish(root, snapId, BUFFER);

    try (var snapshots = new KuzuSnapshots(root, BUFFER, 2000, 2, false, 2, 500L)) {
      snapshots.refresh();
      snapshots.readSession(
          "realonly",
          5,
          session -> {
            assertThat(session.capabilities().allReal()).isTrue();
            assertThat(session.readOnly()).isTrue();

            var ov =
                KuzuAnalyticsQuery.overview(
                    session.connection(), "realonly", 5, "REAL", session.capabilities(), true);
            assertThat(ov.totalAchievements()).isEqualTo(3L);
            assertThat(ov.distinctScholars()).isEqualTo(3L);
            assertThat(ov.qualifiedAuthorships()).isEqualTo(4L);
            assertThat(ov.inSiteCitations()).isEqualTo(2L);

            var cit =
                KuzuCitationIndex.query(
                    session.connection(),
                    5,
                    new KuzuCitationIndex.Request(
                        "w2", KuzuCitationIndex.Direction.OUTGOING, 2, 10, "REAL"),
                    true,
                    true);
            assertThat(cit.nodes())
                .extracting(KuzuCitationIndex.Node::id)
                .containsExactly("w2", "w1", "w3");

            var detail =
                KuzuWorkLookup.find(session.connection(), "w1", "REAL", 5, session.capabilities());
            assertThat(detail.inSiteCitedCount()).isEqualTo(1L);
            assertThat(detail.inSiteReferenceCount()).isEqualTo(1L);

            var path =
                KuzuNativeShortestPath.tryFind(
                    session.connection(), "s1", "s3", GraphFilterCriteria.realOnly(), true);
            assertThat(path).isPresent();
            assertThat(path.get().path()).containsExactly("s1", "s2", "s3");

            var vec =
                KuzuVectorIndex.search(
                    session.connection(),
                    5,
                    new KuzuVectorIndex.Request("m1", List.of(1f, 0f, 0f), "REAL", 2),
                    true);
            assertThat(vec).extracting(KuzuVectorIndex.Hit::id).containsExactly("w1", "w2");
            return null;
          });
    }
  }

  private Path buildFullExport(String generation, long revision) throws IOException {
    Path dir = Files.createDirectory(temporary.resolve("export-" + generation));
    String compactUrl = KuzuUrlCodec.encodeCompact("https://arxiv.org/pdf/2301.00001.pdf");
    try (var db = new Database();
        var conn = new Connection(db)) {
      writeShard(
          conn,
          dir,
          "works",
          """
          UNWIND [
            {id:'w1', title:'Graph indexing', abs:'Abstract about graph indexing.', kind:'PAPER', nature:'REAL', topics:['t-graph'], orgs:['Org A'], yr:2023, url:'%s'},
            {id:'w2', title:'Graph learning', abs:CAST(NULL AS STRING), kind:'PAPER', nature:'REAL', topics:['t-graph'], orgs:['Org A'], yr:2024, url:CAST(NULL AS STRING)},
            {id:'w3', title:'Graph foundations', abs:CAST(NULL AS STRING), kind:'PAPER', nature:'REAL', topics:['t-math'], orgs:['Org B'], yr:2020, url:CAST(NULL AS STRING)},
            {id:'w4', title:'Graph demo', abs:CAST(NULL AS STRING), kind:'PAPER', nature:'SIMULATED', topics:['t-graph'], orgs:['Org A'], yr:2024, url:CAST(NULL AS STRING)}
          ] AS w
          RETURN w.id AS id, w.title AS title, w.abs AS abstract_text, w.kind AS kind, w.nature AS nature,
                 w.topics AS topic_ids, w.orgs AS organizations, CAST(w.yr AS INT32) AS publication_year,
                 w.url AS full_text_url_compact
          """
              .formatted(compactUrl));
      writeShard(conn, dir, "scholars", "UNWIND ['s1','s2','s3','s4'] AS id RETURN id");
      writeShard(
          conn,
          dir,
          "authorships",
          """
          UNWIND [
            {f:'s1', t:'w1'}, {f:'s2', t:'w1'}, {f:'s3', t:'w1'},
            {f:'s2', t:'w2'}, {f:'s4', t:'w2'},
            {f:'s3', t:'w3'}, {f:'s4', t:'w3'}
          ] AS a
          RETURN a.f AS from_id, a.t AS to_id
          """);
      writeShard(
          conn,
          dir,
          "citations",
          """
          UNWIND [
            {f:'w2', t:'w1'},
            {f:'w1', t:'w3'},
            {f:'w4', t:'w1'}
          ] AS c
          RETURN c.f AS from_id, c.t AS to_id
          """);
      writeShard(
          conn,
          dir,
          "embeddings",
          """
          UNWIND [
            {id:'w1', emb:CAST([1.0, 0.0, 0.0] AS FLOAT[3])},
            {id:'w2', emb:CAST([0.0, 1.0, 0.0] AS FLOAT[3])}
          ] AS e
          RETURN e.id AS id, e.emb AS embedding
          """);
    }
    Files.writeString(
        dir.resolve("manifest.properties"),
        """
        generation=%s
        revision=%d
        works=4
        scholars=4
        authorships=7
        citations=3
        scope_columns=true
        year_column=true
        full_text_column=true
        embedding_model=m1
        embedding_dimension=3
        embeddings=2
        """
            .formatted(generation, revision));
    return dir;
  }

  private static void writeShard(Connection conn, Path dir, String table, String query)
      throws IOException {
    Path shard = Files.createDirectory(dir.resolve(table)).resolve("part-00000.parquet");
    KuzuCypher.run(conn, "COPY (" + query + ") TO " + KuzuCypher.fileLiteral(shard));
  }
}
