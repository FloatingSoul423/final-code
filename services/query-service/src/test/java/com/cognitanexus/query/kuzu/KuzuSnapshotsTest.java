package com.cognitanexus.query.kuzu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.ladybugdb.Connection;
import com.ladybugdb.Database;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KuzuSnapshotsTest {

  private static final long BUFFER = 128 * 1024 * 1024;

  @TempDir Path temporary;

  @Test
  void rebuildsParquetAndRejectsSnapshotsOutsidePublishedVersion() throws IOException {
    Path root = temporary.resolve("snapshots");
    String first = KuzuSnapshotBuilder.build(root, input("first", 10, 2), BUFFER);
    KuzuSnapshotBuilder.publish(root, first, BUFFER);

    try (var snapshots = new KuzuSnapshots(root, BUFFER, 2000, 2)) {
      snapshots.refresh();
      assertThat(snapshots.search("first", 10, "graph", "REAL", 2))
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactly("real");
      assertThat(snapshots.search("first", 10, "graph", "ALL", 2))
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactlyInAnyOrder("real", "sample");
      assertUpdating(snapshots, "first", 11);
      assertUpdating(snapshots, "second", 10);

      String second = KuzuSnapshotBuilder.build(root, input("second", 11, 2), BUFFER);
      KuzuSnapshotBuilder.publish(root, second, BUFFER);
      snapshots.refresh();
      assertUpdating(snapshots, "first", 10);
      assertThat(snapshots.search("second", 11, "graph", "REAL", 2)).hasSize(1);
    }
  }

  @Test
  void failedImportKeepsActivePointer() throws IOException {
    Path root = temporary.resolve("snapshots");
    String first = KuzuSnapshotBuilder.build(root, input("first", 10, 2), BUFFER);
    KuzuSnapshotBuilder.publish(root, first, BUFFER);
    Path bad = input("bad", 11, 3);
    assertThatThrownBy(() -> KuzuSnapshotBuilder.build(root, bad, BUFFER))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("counts differ");
    assertThat(Files.readString(root.resolve(KuzuSnapshotBuilder.ACTIVE)).strip()).isEqualTo(first);
  }

  @Test
  void rejectsLegacySnapshotWithoutCreatingOrReplacingFiles() throws IOException {
    Path root = Files.createDirectory(temporary.resolve("legacy-snapshots"));
    String legacyId = UUID.randomUUID().toString();
    Path directory = Files.createDirectory(root.resolve(legacyId));
    Path legacyDatabase = directory.resolve("projection.kuzu");
    Files.writeString(legacyDatabase, "legacy database");
    Path pointer = root.resolve(KuzuSnapshotBuilder.ACTIVE);
    Files.writeString(pointer, legacyId + "\n");

    assertThatThrownBy(() -> KuzuSnapshotBuilder.publish(root, legacyId, BUFFER))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Missing LadybugDB snapshot");
    try (var snapshots = new KuzuSnapshots(root, BUFFER, 2000, 2, true)) {
      snapshots.refresh();
      assertThat(snapshots.currentVersion()).isEmpty();
    }
    assertThat(directory.resolve(KuzuSnapshotBuilder.DATABASE)).doesNotExist();
    assertThat(Files.readString(legacyDatabase)).isEqualTo("legacy database");
    assertThat(Files.readString(pointer).strip()).isEqualTo(legacyId);
  }

  @Test
  void mutatesTextAndAuthorshipAndRemovesWithdrawnWorkAtTheNewRevision() throws IOException {
    Path root = temporary.resolve("snapshots");
    String id = KuzuSnapshotBuilder.build(root, input("first", 10, 2), BUFFER);
    KuzuSnapshotBuilder.publish(root, id, BUFFER);
    var base = new KuzuSnapshotBuilder.Version("first", 10);
    var target = new KuzuSnapshotBuilder.Version("first", 11);

    try (var snapshots = new KuzuSnapshots(root, BUFFER, 2000, 2, true)) {
      snapshots.refresh();
      snapshots.apply(
          new KuzuDelta(
              base,
              target,
              List.of("real", "sample"),
              Map.of(
                  "real",
                  new KuzuDelta.Work(
                      "Quantum mechanics",
                      null,
                      "PAPER",
                      "REAL",
                      2025,
                      List.of("new-author", "author"),
                      List.of(),
                      List.of()))));
      assertUpdating(snapshots, "first", 10);
      assertThat(snapshots.search("first", 11, "graph", "ALL", 2)).isEmpty();
      assertThat(snapshots.search("first", 11, "quantum", "ALL", 2))
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactly("real");
      long authorships =
          snapshots.read(
              "first",
              11,
              connection -> KuzuCypher.count(connection, "MATCH (:Scholar)-[:Authored]->(:Work)"));
      assertThat(authorships).isEqualTo(2);
    }
    try (var snapshots = new KuzuSnapshots(root, BUFFER, 2000, 2, true)) {
      snapshots.refresh();
      assertThat(snapshots.currentVersion()).contains(target);
    }
  }

  @Test
  void multiTermSearchPrefersConjunctiveAndFallsBackToDisjunctiveAndIsolatesFastReads()
      throws IOException {
    Path root = temporary.resolve("snapshots-conj");
    Path dir = Files.createDirectory(temporary.resolve("conj-input"));
    try (var db = new Database();
        var conn = new Connection(db)) {
      writeSource(
          conn,
          dir,
          "works",
          """
          UNWIND [
            {id:'both', title:'Neural network optimization', abs:CAST(NULL AS STRING), kind:'PAPER', nature:'REAL'},
            {id:'only1', title:'Neural biology review', abs:CAST(NULL AS STRING), kind:'PAPER', nature:'REAL'},
            {id:'only2', title:'Computer network routing', abs:CAST(NULL AS STRING), kind:'PAPER', nature:'REAL'}
          ] AS w
          RETURN w.id AS id, w.title AS title, w.abs AS abstract_text, w.kind AS kind, w.nature AS nature
          """);
      writeSource(conn, dir, "scholars", "RETURN 's1' AS id");
      writeSource(conn, dir, "authorships", "RETURN 's1' AS scholar_id, 'both' AS work_id");
    }
    Files.writeString(
        dir.resolve("manifest.properties"),
        "generation=conj\nrevision=1\nworks=3\nscholars=1\nauthorships=1\n");
    String snapId = KuzuSnapshotBuilder.build(root, dir, BUFFER);
    KuzuSnapshotBuilder.publish(root, snapId, BUFFER);

    try (var snapshots = new KuzuSnapshots(root, BUFFER, 2000, 1, false, 2, 0L)) {
      snapshots.refresh();

      // Multi-term conjunctive AND returns only the paper containing both terms
      var andQuery = new KuzuSearchQuery("neural network", "REAL", null, null, null, 10);
      var andOutcome = snapshots.searchWithMode("conj", 1, snapId, andQuery, null, 10);
      assertThat(andOutcome.conjunctive()).isTrue();
      assertThat(andOutcome.hits()).extracting(KuzuSnapshots.Hit::id).containsExactly("both");

      // Multi-term with no conjunctive intersection falls back cleanly to OR
      var fallbackQuery = new KuzuSearchQuery("neural routing", "REAL", null, null, null, 10);
      var fallbackOutcome = snapshots.searchWithMode("conj", 1, snapId, fallbackQuery, null, 10);
      assertThat(fallbackOutcome.conjunctive()).isFalse();
      assertThat(fallbackOutcome.hits())
          .extracting(KuzuSnapshots.Hit::id)
          .containsExactlyInAnyOrder("both", "only1", "only2");

      // Fast-lane permit succeeds even while the single heavy searchPermit is occupied
      snapshots.read(
          "conj",
          1,
          heavyConn -> {
            assertThatThrownBy(() -> snapshots.search("conj", 1, "neural", "REAL", 5))
                .isInstanceOfSatisfying(
                    BusinessException.class,
                    ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
            KuzuWorkLookup.Work fastWork =
                snapshots.readFastSession(
                    "conj",
                    1,
                    snapId,
                    session ->
                        KuzuWorkLookup.find(
                            session.connection(), "both", "REAL", 1, session.capabilities()));
            assertThat(fastWork.id()).isEqualTo("both");
            assertThat(fastWork.title()).isEqualTo("Neural network optimization");
            return null;
          });
    }
  }

  private static void assertUpdating(KuzuSnapshots snapshots, String generation, long revision) {
    assertThatThrownBy(() -> snapshots.search(generation, revision, "graph", "ALL", 2))
        .isInstanceOfSatisfying(
            BusinessException.class,
            exception -> assertThat(exception.errorCode()).isEqualTo(ErrorCode.VIEW_UPDATING));
  }

  private Path input(String generation, long revision, int workCount) throws IOException {
    Path input = Files.createDirectory(temporary.resolve(generation));
    try (var database = new Database();
        var connection = new Connection(database)) {
      writeSource(
          connection,
          input,
          "works",
          """
          UNWIND ['real', 'sample'] AS id
          RETURN id, 'Graph indexing' AS title, CAST(NULL AS STRING) AS abstract_text,
                 'PAPER' AS kind, CASE WHEN id = 'real' THEN 'REAL' ELSE 'SIMULATED' END AS nature
          """);
      writeSource(connection, input, "scholars", "RETURN 'author' AS id");
      writeSource(
          connection, input, "authorships", "RETURN 'author' AS scholar_id, 'real' AS work_id");
    }
    Files.writeString(
        input.resolve("manifest.properties"),
        "generation=%s%nrevision=%d%nworks=%d%nscholars=1%nauthorships=1%n"
            .formatted(generation, revision, workCount));
    return input;
  }

  private static void writeSource(Connection connection, Path input, String table, String query)
      throws IOException {
    Path shard = Files.createDirectory(input.resolve(table)).resolve("part-00000.parquet");
    KuzuCypher.run(connection, "COPY (" + query + ") TO " + KuzuCypher.fileLiteral(shard));
  }
}
