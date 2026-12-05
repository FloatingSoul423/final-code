package com.cognitanexus.core.portal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cognitanexus.core.portal.domain.ClaimEvidence;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class S3ObjectStoreTest {

  @TempDir Path tempDir;

  private HttpServer server;
  private Map<String, byte[]> objects;
  private AtomicReference<String> lastAuthHeader;
  private AtomicReference<String> lastPath;
  private S3ObjectStore store;

  @BeforeEach
  void setUp() throws IOException {
    objects = new ConcurrentHashMap<>();
    lastAuthHeader = new AtomicReference<>();
    lastPath = new AtomicReference<>();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          String path = exchange.getRequestURI().getRawPath();
          lastPath.set(path);
          lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
          String method = exchange.getRequestMethod();
          if ("PUT".equals(method)) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            objects.put(path, body);
            exchange.sendResponseHeaders(200, -1);
          } else if ("GET".equals(method)) {
            byte[] data = objects.get(path);
            if (data == null) {
              exchange.sendResponseHeaders(404, -1);
            } else {
              exchange.sendResponseHeaders(200, data.length);
              exchange.getResponseBody().write(data);
            }
          } else if ("DELETE".equals(method)) {
            byte[] removed = objects.remove(path);
            exchange.sendResponseHeaders(removed == null ? 404 : 204, -1);
          } else {
            exchange.sendResponseHeaders(405, -1);
          }
          exchange.close();
        });
    server.start();
    String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
    store =
        new S3ObjectStore(
            true,
            endpoint,
            "ap-tokyo-1",
            "cn-private",
            "ak-demo",
            "sk-demo-secret",
            "proofs",
            Duration.ofSeconds(5),
            Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"), ZoneOffset.UTC));
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void signsSigV4PathStyleAndRoundTripsClaimEvidenceThroughS3() {
    EvidenceStorage storage = new EvidenceStorage(tempDir.toString(), store);
    byte[] pdfBytes = "%PDF-1.7\nsample-claim-proof".getBytes(StandardCharsets.UTF_8);

    ClaimEvidence evidence = storage.store("clm_1", "employment.pdf", "application/pdf", pdfBytes);

    assertThat(lastPath.get()).isEqualTo("/cn-private/proofs/" + evidence.fileRef());
    assertThat(lastAuthHeader.get())
        .startsWith("AWS4-HMAC-SHA256 Credential=ak-demo/20261205/ap-tokyo-1/s3/aws4_request,")
        .contains("SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date, Signature=");
    assertThat(storage.read(evidence.fileRef())).isEqualTo(pdfBytes);
    assertThat(storage.delete(evidence.fileRef())).isTrue();
    assertThat(storage.delete(evidence.fileRef())).isFalse();
    assertThatThrownBy(() -> storage.read(evidence.fileRef()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
  }

  @Test
  void rejectsNonHttpsRemoteEndpointAndPathTraversal() {
    assertThatThrownBy(
            () ->
                new S3ObjectStore(
                    true,
                    "http://example.com",
                    "ap-tokyo-1",
                    "bucket",
                    "ak",
                    "sk",
                    "proofs",
                    Duration.ofSeconds(5),
                    Clock.systemUTC()))
        .isInstanceOf(IllegalArgumentException.class);

    EvidenceStorage storage = new EvidenceStorage(tempDir.toString(), store);
    assertThatThrownBy(() -> storage.read("../escape.pdf"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
  }
}
