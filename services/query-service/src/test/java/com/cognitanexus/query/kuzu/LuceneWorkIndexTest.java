package com.cognitanexus.query.kuzu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cognitanexus.query.consistency.PublicBarrierGuard;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ladybugdb.Connection;
import com.ladybugdb.Database;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LuceneWorkIndexTest {

  private static final long BUFFER = 128 * 1024 * 1024;

  @TempDir Path temporary;

  @Test
  void buildsCompanionIndexSupportsFiltersPaginationFallbackAndIncrementalReplay()
      throws IOException {
    Path root = temporary.resolve("snapshots");
    Path export = buildExport("gen-luc", 10);
    String snapId = KuzuSnapshotBuilder.build(root, export, BUFFER);
    long indexed = KuzuSnapshotBuilder.buildLucene(root, snapId, export, 2);
    assertThat(indexed).isEqualTo(5L);
    KuzuSnapshotBuilder.publish(root, snapId, BUFFER);

    try (var snapshots = new KuzuSnapshots(root, BUFFER, 2000, 2, true, 2, 500L, true)) {
      snapshots.refresh();
      assertThat(snapshots.isLuceneActive()).isTrue();

      // 1. Multi-term AND prefers intersection, then falls back to OR when empty
      var andQuery = new KuzuSearchQuery("neural network", "REAL", null, null, null, 10);
      var andOut = snapshots.searchWithMode("gen-luc", 10, snapId, andQuery, null, 10);
      assertThat(andOut.conjunctive()).isTrue();
      assertThat(andOut.hits())
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactlyInAnyOrder("w1", "w2", "w3");
      assertThat(andOut.docIds()).hasSize(3);

      var orFallback = new KuzuSearchQuery("neural routing", "REAL", null, null, null, 10);
      var orOut = snapshots.searchWithMode("gen-luc", 10, snapId, orFallback, null, 10);
      assertThat(orOut.conjunctive()).isFalse();
      assertThat(orOut.hits())
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactlyInAnyOrder("w1", "w2", "w3", "w4");

      // 2. Scope, kind, topic, organization, year range & null-year exclusion
      var filtered =
          new KuzuSearchQuery("neural network", "REAL", "PAPER", "t-ai", "Org A", 2023, 2024, 10);
      var filteredHits = snapshots.search("gen-luc", 10, snapId, filtered, null, 10);
      assertThat(filteredHits)
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactlyInAnyOrder("w1", "w2");
      assertThat(
              filteredHits.stream()
                  .filter(h -> h.id().equals("w1"))
                  .findFirst()
                  .orElseThrow()
                  .fullTextUrl())
          .isEqualTo("https://arxiv.org/pdf/2401.00001.pdf");

      // ALL scope includes SIMULATED w5; REAL excludes it
      var allScope = new KuzuSearchQuery("neural network", "ALL", null, null, null, 10);
      assertThat(snapshots.search("gen-luc", 10, snapId, allScope, null, 10))
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactlyInAnyOrder("w1", "w2", "w3", "w5");

      // 3. Multi-page searchAfter cursor pagination via KuzuSearchPageService (zero dupes, zero
      // skips)
      PublicBarrierGuard guard = mock(PublicBarrierGuard.class);
      when(guard.assertPubliclyServed())
          .thenReturn(new PublicBarrierGuard.BarrierSnapshot(10, 10, 10, 10, "gen-luc"));
      var json = new ObjectMapper();
      var cache = new KuzuSearchCache(snapshots, json, null, 16, Duration.ofSeconds(20));
      var metrics = new KuzuMetrics(new SimpleMeterRegistry(), snapshots);
      var pageService = new KuzuSearchPageService(guard, snapshots, cache, json, metrics);

      var pageQuery = new KuzuSearchQuery("neural network", "REAL", null, null, null, 2);
      var page1 = pageService.search(pageQuery, null);
      assertThat(page1.items()).hasSize(2);
      assertThat(page1.nextCursor()).isNotNull();

      var page2 = pageService.search(pageQuery, page1.nextCursor());
      assertThat(page2.items()).hasSize(1);
      assertThat(page2.nextCursor()).isNull();
      assertThat(
              java.util.stream.Stream.concat(page1.items().stream(), page2.items().stream())
                  .map(KuzuSnapshots.Hit::id)
                  .toList())
          .containsExactlyInAnyOrder("w1", "w2", "w3");

      // 4. Incremental delta: withdraw w2, add w6 -> Lucene reflects rev 11 immediately
      snapshots.apply(
          new KuzuDelta(
              new KuzuSnapshotBuilder.Version("gen-luc", 10),
              new KuzuSnapshotBuilder.Version("gen-luc", 11),
              List.of("w2", "w6"),
              Map.of(
                  "w6",
                  new KuzuDelta.Work(
                      "Quantum photonic neural network",
                      null,
                      "PAPER",
                      "REAL",
                      2025,
                      List.of("s1"),
                      List.of("t-ai"),
                      List.of("Org A")))));
      assertThat(snapshots.search("gen-luc", 11, snapId, andQuery, null, 10))
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactlyInAnyOrder("w1", "w3", "w6");
      assertThatThrownBy(() -> snapshots.search("gen-luc", 10, snapId, andQuery, null, 10))
          .isInstanceOfSatisfying(
              BusinessException.class,
              ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.VIEW_UPDATING));
    }

    // 5. Rollback switch: luceneEnabled=false cleanly routes back to Kuzu FTS
    try (var kuzuOnly = new KuzuSnapshots(root, BUFFER, 2000, 2, false, 2, 500L, false)) {
      kuzuOnly.refresh();
      assertThat(kuzuOnly.isLuceneActive()).isFalse();
      assertThat(
              kuzuOnly.search(
                  "gen-luc",
                  11,
                  snapId,
                  new KuzuSearchQuery("quantum photonic", "REAL", null, null, null, 10),
                  null,
                  10))
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactly("w6");
    }
  }

  private Path buildExport(String generation, long revision) throws IOException {
    Path dir = Files.createDirectory(temporary.resolve("export-" + generation));
    String compactUrl = KuzuUrlCodec.encodeCompact("https://arxiv.org/pdf/2401.00001.pdf");
    try (var db = new Database();
        var conn = new Connection(db)) {
      writeShard(
          conn,
          dir,
          "works",
          """
          UNWIND [
            {id:'w1', title:'Deep neural network optimization', abs:'A', kind:'PAPER', nature:'REAL', topics:['t-ai'], orgs:['Org A'], yr:2024, url:'%s'},
            {id:'w2', title:'Graph neural network survey', abs:'B', kind:'PAPER', nature:'REAL', topics:['t-ai'], orgs:['Org A'], yr:2023, url:CAST(NULL AS STRING)},
            {id:'w3', title:'Sparse neural network hardware', abs:'C', kind:'PAPER', nature:'REAL', topics:['t-hw'], orgs:['Org B'], yr:CAST(NULL AS INT32), url:CAST(NULL AS STRING)},
            {id:'w4', title:'Adaptive packet routing protocol', abs:'D', kind:'PAPER', nature:'REAL', topics:['t-net'], orgs:['Org A'], yr:2022, url:CAST(NULL AS STRING)},
            {id:'w5', title:'Simulated neural network benchmark', abs:'E', kind:'PAPER', nature:'SIMULATED', topics:['t-ai'], orgs:['Org A'], yr:2024, url:CAST(NULL AS STRING)}
          ] AS w
          RETURN w.id AS id, w.title AS title, w.abs AS abstract_text, w.kind AS kind, w.nature AS nature,
                 w.topics AS topic_ids, w.orgs AS organizations, CAST(w.yr AS INT32) AS publication_year,
                 w.url AS full_text_url_compact
          """
              .formatted(compactUrl));
      writeShard(conn, dir, "scholars", "RETURN 's1' AS id");
      writeShard(conn, dir, "authorships", "RETURN 's1' AS from_id, 'w1' AS to_id");
    }
    Files.writeString(
        dir.resolve("manifest.properties"),
        """
        generation=%s
        revision=%d
        works=5
        scholars=1
        authorships=1
        scope_columns=true
        year_column=true
        full_text_column=true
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
