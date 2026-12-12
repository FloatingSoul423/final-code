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
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KuzuSemanticSearchServiceTest {

  private static final long BUFFER = 128 * 1024 * 1024;

  @TempDir Path temporary;

  @Test
  void encodesTextViaHttpAndReturnsVectorHits() throws Exception {
    Path root = temporary.resolve("snaps");
    Path export = buildVectorExport("gen1", 5);
    String snapId = KuzuSnapshotBuilder.build(root, export, BUFFER);
    KuzuSnapshotBuilder.publish(root, snapId, BUFFER);

    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/embed",
        exchange -> {
          byte[] body =
              "{\"model\":\"m1\",\"embedding\":[0.98,0.02,0.0]}".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();

    PublicBarrierGuard guard = mock(PublicBarrierGuard.class);
    when(guard.assertPubliclyServed())
        .thenReturn(new PublicBarrierGuard.BarrierSnapshot(5, 5, 5, 5, "gen1"));

    try (var snapshots = new KuzuSnapshots(root, BUFFER, 2000, 2, false)) {
      snapshots.refresh();
      String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
      var service =
          new KuzuSemanticSearchService(
              guard, snapshots, new ObjectMapper(), true, baseUrl, "m1", 3000);

      var status = service.status();
      assertThat(status.available()).isTrue();
      assertThat(status.snapshotModel()).isEqualTo("m1");
      assertThat(status.snapshotDimension()).isEqualTo(3L);

      var page = service.search("graph indexing", "REAL", 5);
      assertThat(page.model()).isEqualTo("m1");
      assertThat(page.items()).extracting(KuzuVectorIndex.Hit::id).containsExactly("w1", "w2");

      // Disabled encoder fails closed with DEPENDENCY_UNAVAILABLE
      var disabled =
          new KuzuSemanticSearchService(
              guard, snapshots, new ObjectMapper(), false, baseUrl, "m1", 3000);
      assertThat(disabled.status().available()).isFalse();
      assertThatThrownBy(() -> disabled.search("graph", "REAL", 5))
          .isInstanceOfSatisfying(
              BusinessException.class,
              ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    } finally {
      server.stop(0);
    }
  }

  private Path buildVectorExport(String generation, long revision) throws IOException {
    Path dir = Files.createDirectory(temporary.resolve("vec-export"));
    try (var db = new Database();
        var conn = new Connection(db)) {
      writeShard(
          conn,
          dir,
          "works",
          """
          UNWIND [
            {id:'w1', title:'Graph indexing', abs:'A', kind:'PAPER', nature:'REAL'},
            {id:'w2', title:'Quantum optics', abs:'B', kind:'PAPER', nature:'REAL'}
          ] AS w
          RETURN w.id AS id, w.title AS title, w.abs AS abstract_text, w.kind AS kind, w.nature AS nature
          """);
      writeShard(conn, dir, "scholars", "RETURN 's1' AS id");
      writeShard(conn, dir, "authorships", "RETURN 's1' AS from_id, 'w1' AS to_id");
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
        works=2
        scholars=1
        authorships=1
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
