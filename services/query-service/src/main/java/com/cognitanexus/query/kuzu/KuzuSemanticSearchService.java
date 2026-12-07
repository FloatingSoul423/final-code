package com.cognitanexus.query.kuzu;

import com.cognitanexus.query.consistency.PublicBarrierGuard;
import com.cognitanexus.query.platform.scope.DataNatureScope;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 面向公开端点的在线文本语义检索桥接（AD #3）。
 *
 * <p>调用可配置的轻量化向量编码端点（兼容自建 {@code POST /embed} 与 Ollama {@code /api/embed}），
 * 将自然语言查询转为稠密向量后再交由 {@link KuzuVectorIndex#search} 在同快照版本上做 HNSW 召回。
 * 编码服务关闭、超时或当前快照未发布 HNSW 索引时一律显式失败，绝不静默伪造相似度。
 */
final class KuzuSemanticSearchService {

  private static final Logger log = LoggerFactory.getLogger(KuzuSemanticSearchService.class);
  private static final int MAX_QUERY_LENGTH = 500;
  private static final int MAX_LIMIT = 100;

  private final PublicBarrierGuard guard;
  private final KuzuSnapshots snapshots;
  private final ObjectMapper json;
  private final boolean enabled;
  private final String baseUrl;
  private final String model;
  private final Duration timeout;
  private final HttpClient http;

  KuzuSemanticSearchService(
      PublicBarrierGuard guard,
      KuzuSnapshots snapshots,
      ObjectMapper json,
      boolean enabled,
      String baseUrl,
      String model,
      long timeoutMs) {
    this.guard = guard;
    this.snapshots = snapshots;
    this.json = json;
    this.enabled = enabled;
    this.baseUrl = baseUrl == null ? "" : baseUrl.strip().replaceAll("/+$", "");
    this.model = model == null ? "" : model.strip();
    this.timeout = Duration.ofMillis(Math.max(timeoutMs, 1000L));
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  Status status() {
    var barrier = guard.assertPubliclyServed();
    String generation = barrier.activeGeneration();
    long revision = barrier.publishedRevision();
    KuzuVectorIndex.Metadata meta =
        snapshots.readFast(
            generation, revision, connection -> KuzuVectorIndex.describe(connection).orElse(null));
    boolean snapshotReady = meta != null && meta.revision() == revision;
    boolean encoderConfigured = enabled && !baseUrl.isEmpty() && !model.isEmpty();
    boolean modelMatches = meta != null && meta.model().equals(model);
    boolean available = encoderConfigured && snapshotReady && modelMatches;
    String reason;
    if (!encoderConfigured) {
      reason = "在线向量编码服务未启用（CN_KUZU_EMBEDDING_ENABLED=false）";
    } else if (meta == null) {
      reason = "当前 Kùzu 快照尚未构建 HNSW 向量表（EmbeddingMeta 不存在）";
    } else if (meta.revision() != revision) {
      reason = "当前快照向量修订(" + meta.revision() + ")落后于已发布修订(" + revision + ")，待增量向量刷新";
    } else if (!modelMatches) {
      reason = "编码模型(" + model + ")与快照向量模型(" + meta.model() + ")不一致";
    } else {
      reason = "语义向量检索就绪";
    }
    return new Status(
        available,
        encoderConfigured,
        model.isEmpty() ? null : model,
        snapshotReady,
        meta == null ? null : meta.model(),
        meta == null ? null : meta.dimension(),
        meta == null ? null : meta.revision(),
        generation,
        revision,
        reason);
  }

  Page search(String rawQuery, String dataNature, int limit) {
    if (rawQuery == null || rawQuery.isBlank() || rawQuery.length() > MAX_QUERY_LENGTH) {
      throw BusinessException.invalidArgument("语义检索文本长度必须在 1 到 " + MAX_QUERY_LENGTH + " 之间");
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      throw BusinessException.invalidArgument("语义检索 limit 必须在 1 到 " + MAX_LIMIT + " 之间");
    }
    if (!enabled || baseUrl.isEmpty() || model.isEmpty()) {
      throw new BusinessException(
          ErrorCode.DEPENDENCY_UNAVAILABLE,
          "在线向量编码服务未启用（CN_KUZU_EMBEDDING_ENABLED=false），暂无法执行语义检索");
    }
    String query = rawQuery.strip();
    String scope = DataNatureScope.label(DataNatureScope.normalize(dataNature));
    var barrier = guard.assertPubliclyServed();
    String generation = barrier.activeGeneration();
    long revision = barrier.publishedRevision();

    // 先核实快照具备同版本 HNSW 索引，避免无谓调用外部编码服务。
    KuzuVectorIndex.Metadata meta =
        snapshots.readFast(
            generation, revision, connection -> KuzuVectorIndex.describe(connection).orElse(null));
    if (meta == null || meta.revision() != revision) {
      throw new BusinessException(ErrorCode.VIEW_UPDATING, "当前版本的向量索引尚未发布");
    }
    if (!meta.model().equals(model)) {
      throw BusinessException.invalidArgument(
          "在线向量编码模型(" + model + ")与当前索引模型(" + meta.model() + ")不一致");
    }

    List<Float> vector = encode(query);
    var request = new KuzuVectorIndex.Request(model, vector, scope, limit);
    List<KuzuVectorIndex.Hit> hits =
        snapshots.readSession(
            generation,
            revision,
            session ->
                KuzuVectorIndex.search(
                    session.connection(), revision, request, session.capabilities().allReal()));
    return new Page(generation, revision, scope, model, query, hits);
  }

  List<Float> encode(String query) {
    String endpoint = baseUrl.endsWith("/embed") ? baseUrl : baseUrl + "/embed";
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("model", model);
    body.put("text", query);
    body.put("input", query);
    byte[] payload;
    try {
      payload = json.writeValueAsBytes(body);
    } catch (IOException ex) {
      throw new IllegalStateException("Failed to serialize embedding request", ex);
    }
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
            .build();
    try {
      HttpResponse<String> response =
          http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (response.statusCode() < 200 || response.statusCode() >= 300) {
        log.warn("Embedding service returned HTTP {}", response.statusCode());
        throw new BusinessException(
            ErrorCode.DEPENDENCY_UNAVAILABLE, "向量编码服务暂不可用（HTTP " + response.statusCode() + "）");
      }
      JsonNode root = json.readTree(response.body());
      JsonNode arr = root.path("embedding");
      if (!arr.isArray()) {
        JsonNode nested = root.path("embeddings");
        if (nested.isArray() && !nested.isEmpty() && nested.get(0).isArray()) {
          arr = nested.get(0);
        }
      }
      if (!arr.isArray() || arr.isEmpty()) {
        throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "向量编码服务返回格式无效");
      }
      List<Float> vector = new ArrayList<>(arr.size());
      for (JsonNode n : arr) {
        if (!n.isNumber()) {
          throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "向量编码服务包含非数值分量");
        }
        vector.add((float) n.asDouble());
      }
      return List.copyOf(vector);
    } catch (BusinessException ex) {
      throw ex;
    } catch (IOException ex) {
      log.warn("Embedding service request failed: {}", ex.getMessage());
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "向量编码服务连接失败或超时");
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "向量编码请求被中断");
    }
  }

  record Status(
      boolean available,
      boolean encoderEnabled,
      String encoderModel,
      boolean snapshotVectorReady,
      String snapshotModel,
      Long snapshotDimension,
      Long snapshotRevision,
      String generation,
      long publishedRevision,
      String reason) {}

  record Page(
      String generation,
      long publishedRevision,
      String dataNatureScope,
      String model,
      String query,
      List<KuzuVectorIndex.Hit> items) {}
}
