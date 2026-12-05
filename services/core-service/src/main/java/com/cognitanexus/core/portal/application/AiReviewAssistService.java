package com.cognitanexus.core.portal.application;

import com.cognitanexus.core.platform.audit.AuditRecorder;
import com.cognitanexus.core.platform.security.ActorContext;
import com.cognitanexus.core.platform.security.Capabilities;
import com.cognitanexus.core.platform.security.RoleNames;
import com.cognitanexus.core.portal.domain.ClaimEvidence;
import com.cognitanexus.core.portal.domain.ClaimRequest;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 审核与治理 AI 辅助服务（RapidOCR + Ollama）。
 *
 * <p>依据：ADR-006 §4。本服务<b>只输出带来源与免责标记的辅助建议（{@code advisoryOnly=true}）</b>，
 * 绝不自动批准认领、绝不自动合并实体、绝不覆盖权威数据；外部模型未开启或超时时显式返回 503，
 * 不阻塞人工审核主流程。
 */
@Service
public class AiReviewAssistService {

  private static final Logger log = LoggerFactory.getLogger(AiReviewAssistService.class);
  private static final Set<String> VALID_RECOMMENDATIONS =
      Set.of("LIKELY_SAME", "LIKELY_DIFFERENT", "UNCERTAIN");
  private static final List<String> CERT_KEYWORDS =
      List.of("在职证明", "聘书", "工作证", "立项通知", "基金", "研究员", "教授", "博士", "大学", "学院", "研究所");

  private final PortalRepositories.ClaimRequestRepository claims;
  private final EvidenceStorage evidenceStorage;
  private final AuditRecorder audit;
  private final ObjectMapper json;
  private final boolean ocrEnabled;
  private final String ocrBaseUrl;
  private final Duration ocrTimeout;
  private final boolean ollamaEnabled;
  private final String ollamaBaseUrl;
  private final String ollamaModel;
  private final Duration ollamaTimeout;
  private final HttpClient http;

  @Autowired
  public AiReviewAssistService(
      PortalRepositories.ClaimRequestRepository claims,
      EvidenceStorage evidenceStorage,
      AuditRecorder audit,
      ObjectMapper json,
      @Value("${cn.ai.ocr.enabled:false}") boolean ocrEnabled,
      @Value("${cn.ai.ocr.base-url:http://127.0.0.1:8091}") String ocrBaseUrl,
      @Value("${cn.ai.ocr.timeout-ms:15000}") long ocrTimeoutMs,
      @Value("${cn.ai.ollama.enabled:false}") boolean ollamaEnabled,
      @Value("${cn.ai.ollama.base-url:http://127.0.0.1:11434}") String ollamaBaseUrl,
      @Value("${cn.ai.ollama.model:qwen2.5:7b}") String ollamaModel,
      @Value("${cn.ai.ollama.timeout-ms:25000}") long ollamaTimeoutMs) {
    this.claims = claims;
    this.evidenceStorage = evidenceStorage;
    this.audit = audit;
    this.json = json;
    this.ocrEnabled = ocrEnabled;
    this.ocrBaseUrl = normalizeBaseUrl(ocrBaseUrl);
    this.ocrTimeout = Duration.ofMillis(Math.max(ocrTimeoutMs, 1000));
    this.ollamaEnabled = ollamaEnabled;
    this.ollamaBaseUrl = normalizeBaseUrl(ollamaBaseUrl);
    this.ollamaModel = ollamaModel == null ? "" : ollamaModel.strip();
    this.ollamaTimeout = Duration.ofMillis(Math.max(ollamaTimeoutMs, 1000));
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  /** 对已上传认领证明材料调用 RapidOCR 提取辅助核验文本与关键词线索。 */
  public OcrSuggestion extractClaimEvidence(
      ActorContext actor, String claimId, String evidenceId, String expectedScholarName) {
    Capabilities.require(actor, RoleNames.CAP_CLAIM_REVIEW);
    if (!ocrEnabled || ocrBaseUrl.isEmpty()) {
      throw new BusinessException(
          ErrorCode.DEPENDENCY_UNAVAILABLE, "RapidOCR 审核辅助服务未启用（CN_OCR_ENABLED=false）");
    }
    ClaimRequest claim =
        claims.findClaimById(claimId).orElseThrow(() -> BusinessException.notFound("认领申请不存在"));
    ClaimEvidence evidence =
        claims
            .findEvidence(evidenceId)
            .filter(item -> item.claimRequestId().equals(claim.id()))
            .orElseThrow(() -> BusinessException.notFound("认领材料不存在"));

    byte[] content = evidenceStorage.read(evidence.fileRef());
    Map<String, Object> reqBody = new LinkedHashMap<>();
    reqBody.put("contentType", evidence.contentType());
    reqBody.put("contentBase64", Base64.getEncoder().encodeToString(content));

    JsonNode resp = postJson(ocrBaseUrl + "/ocr", reqBody, ocrTimeout, "RapidOCR");
    List<String> lines = new ArrayList<>();
    double sumConfidence = 0.0;
    int scoredCount = 0;
    JsonNode items = resp.path("lines");
    if (items.isArray()) {
      for (JsonNode item : items) {
        String text = item.isTextual() ? item.asText() : item.path("text").asText("");
        if (!text.isBlank()) {
          lines.add(text.strip());
        }
        if (item.has("confidence") && item.get("confidence").isNumber()) {
          sumConfidence += item.get("confidence").asDouble();
          scoredCount++;
        }
      }
    }
    String fullText = String.join("\n", lines);
    if (fullText.length() > 4000) {
      fullText = fullText.substring(0, 4000);
    }
    List<String> matchedKeywords = CERT_KEYWORDS.stream().filter(fullText::contains).toList();
    boolean scholarNameMatched =
        expectedScholarName != null
            && !expectedScholarName.isBlank()
            && fullText
                .toLowerCase(Locale.ROOT)
                .contains(expectedScholarName.strip().toLowerCase(Locale.ROOT));
    double avgConfidence = scoredCount == 0 ? 0.0 : sumConfidence / scoredCount;

    audit.record(
        AuditRecorder.AuditEntry.of(
            actor,
            "CLAIM_EVIDENCE_OCR_ASSISTED",
            "CLAIM_REQUEST",
            claimId,
            null,
            Map.of(
                "evidenceId",
                evidenceId,
                "lineCount",
                lines.size(),
                "keywordHits",
                matchedKeywords.size(),
                "scholarNameMatched",
                scholarNameMatched),
            "调用 RapidOCR 生成认领材料核验建议（原文不入审计）"));

    return new OcrSuggestion(
        claimId,
        evidenceId,
        "RapidOCR",
        true,
        lines.size(),
        avgConfidence,
        scholarNameMatched,
        matchedKeywords,
        fullText,
        Instant.now(),
        "仅作人工核验参考，不构成自动通过或身份证明背书。");
  }

  /** 调用本地/私有 Ollama 对疑似同名学者实体给出消歧建议（不自动合并）。 */
  public DisambiguationSuggestion assistDisambiguation(
      ActorContext actor, DisambiguationInput input) {
    if (actor == null || actor.accountId() == null) {
      throw new BusinessException(ErrorCode.AUTH_REQUIRED, "请先登录");
    }
    if (!Capabilities.has(actor, RoleNames.CAP_GOVERNANCE_MANAGE)
        && !Capabilities.has(actor, RoleNames.CAP_CLAIM_REVIEW)) {
      throw BusinessException.accessDenied("需要治理或审核能力才可使用消歧辅助");
    }
    ensureOllamaEnabled();
    if (input == null || input.left() == null || input.right() == null) {
      throw BusinessException.invalidArgument("必须提供左右两条候选档案摘要");
    }

    String prompt =
        """
        你是学术数据治理辅助助手。请根据以下两条学者档案的结构化事实，判断它们是否可能指向同一位现实学者。
        严格规则：仅依据提供的字段判断，不要编造未提供的事实；证据不足时返回 UNCERTAIN。
        只输出一个 JSON 对象，字段如下：
        {"recommendation":"LIKELY_SAME|LIKELY_DIFFERENT|UNCERTAIN","confidence":0.0,"reasoning":"简明中文依据","matchedSignals":["..."],"conflictSignals":["..."]}

        档案 A：%s
        档案 B：%s
        """
            .formatted(serializeQuietly(input.left()), serializeQuietly(input.right()));

    JsonNode parsed = callOllamaJson(prompt);
    String rec = parsed.path("recommendation").asText("UNCERTAIN").strip().toUpperCase(Locale.ROOT);
    if (!VALID_RECOMMENDATIONS.contains(rec)) {
      rec = "UNCERTAIN";
    }
    double confidence = clampUnit(parsed.path("confidence").asDouble(0.0));
    String reasoning = truncate(parsed.path("reasoning").asText("模型未给出明确说明"), 1000);
    List<String> matched = readStringList(parsed.path("matchedSignals"), 10);
    List<String> conflicts = readStringList(parsed.path("conflictSignals"), 10);

    audit.record(
        AuditRecorder.AuditEntry.of(
            actor,
            "AI_DISAMBIGUATION_ASSISTED",
            "GOVERNANCE",
            input.candidateId() == null ? "ad-hoc" : input.candidateId(),
            null,
            Map.of("model", ollamaModel, "recommendation", rec, "confidence", confidence),
            "调用 Ollama 生成同名消歧建议（不触发自动合并）"));

    return new DisambiguationSuggestion(
        input.candidateId(),
        "Ollama",
        ollamaModel,
        true,
        rec,
        confidence,
        reasoning,
        matched,
        conflicts,
        Instant.now(),
        "本结果仅为人工审核辅助建议，不可绕过稳定标识规则自动合并。");
  }

  /** 调用本地/私有 Ollama 对热点关键词与年份统计生成带引用的摘要建议。 */
  public HotspotSummarySuggestion summarizeHotspots(ActorContext actor, HotspotSummaryInput input) {
    if (actor == null || actor.accountId() == null) {
      throw new BusinessException(ErrorCode.AUTH_REQUIRED, "请先登录");
    }
    if (!Capabilities.has(actor, RoleNames.CAP_AUDIT_READ)
        && !Capabilities.has(actor, RoleNames.CAP_CLAIM_REVIEW)
        && !Capabilities.has(actor, RoleNames.CAP_GOVERNANCE_MANAGE)) {
      throw BusinessException.accessDenied("需要审核或管理权限才可生成热点摘要建议");
    }
    ensureOllamaEnabled();
    if (input == null || input.keywords() == null || input.keywords().isEmpty()) {
      throw BusinessException.invalidArgument("热点关键词列表不能为空");
    }
    if (input.keywords().size() > 50) {
      throw BusinessException.invalidArgument("单次热点摘要最多支持 50 个关键词");
    }

    String prompt =
        """
        你是学术平台热点洞察助手。请仅根据以下平台统计出的关键词与频次，写出不超过 200 字的中文趋势摘要。
        不要编造未在列表中出现的数字或机构。只输出 JSON：
        {"summary":"总述","highlights":["要点1","要点2"],"citedKeywords":["引用的关键词"]}

        口径：%s，年份范围：%s-%s
        关键词统计：%s
        """
            .formatted(
                input.dataNature() == null ? "REAL" : input.dataNature(),
                input.yearFrom() == null ? "不限" : input.yearFrom(),
                input.yearTo() == null ? "不限" : input.yearTo(),
                serializeQuietly(input.keywords()));

    JsonNode parsed = callOllamaJson(prompt);
    String summary = truncate(parsed.path("summary").asText(""), 1000);
    if (summary.isBlank()) {
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Ollama 返回的摘要内容为空");
    }
    List<String> highlights = readStringList(parsed.path("highlights"), 8);
    List<String> cited = readStringList(parsed.path("citedKeywords"), 20);

    return new HotspotSummarySuggestion(
        "Ollama",
        ollamaModel,
        true,
        summary,
        highlights,
        cited,
        Instant.now(),
        "摘要基于传入的平台统计口径自动生成，仅供参考。");
  }

  private void ensureOllamaEnabled() {
    if (!ollamaEnabled || ollamaBaseUrl.isEmpty() || ollamaModel.isEmpty()) {
      throw new BusinessException(
          ErrorCode.DEPENDENCY_UNAVAILABLE, "Ollama 辅助服务未启用（CN_OLLAMA_ENABLED=false）");
    }
  }

  private JsonNode callOllamaJson(String prompt) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("model", ollamaModel);
    body.put("prompt", prompt);
    body.put("stream", false);
    body.put("format", "json");
    JsonNode envelope = postJson(ollamaBaseUrl + "/api/generate", body, ollamaTimeout, "Ollama");
    String raw = envelope.path("response").asText("");
    if (raw.isBlank()) {
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Ollama 未返回有效响应");
    }
    try {
      return json.readTree(raw);
    } catch (IOException ex) {
      log.warn("Ollama 返回非 JSON 文本: {}", ex.getMessage());
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Ollama 返回格式无法解析");
    }
  }

  private JsonNode postJson(String url, Object payload, Duration timeout, String serviceName) {
    byte[] bytes;
    try {
      bytes = json.writeValueAsBytes(payload);
    } catch (IOException ex) {
      throw new IllegalStateException("Failed to serialize AI request", ex);
    }
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
            .build();
    try {
      HttpResponse<String> response =
          http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (response.statusCode() < 200 || response.statusCode() >= 300) {
        log.warn("{} 返回非 2xx 状态码: {}", serviceName, response.statusCode());
        throw new BusinessException(
            ErrorCode.DEPENDENCY_UNAVAILABLE,
            serviceName + " 服务暂不可用（HTTP " + response.statusCode() + "）");
      }
      return json.readTree(response.body());
    } catch (BusinessException ex) {
      throw ex;
    } catch (IOException ex) {
      log.warn("{} 调用失败: {}", serviceName, ex.getMessage());
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, serviceName + " 服务连接失败或超时");
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, serviceName + " 调用被中断");
    }
  }

  private String serializeQuietly(Object obj) {
    try {
      return json.writeValueAsString(obj);
    } catch (IOException ex) {
      return "{}";
    }
  }

  private static List<String> readStringList(JsonNode node, int maxItems) {
    if (!node.isArray()) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (JsonNode item : node) {
      if (out.size() >= maxItems) {
        break;
      }
      String text = item.asText("").strip();
      if (!text.isEmpty()) {
        out.add(truncate(text, 200));
      }
    }
    return List.copyOf(out);
  }

  private static double clampUnit(double value) {
    if (!Double.isFinite(value)) {
      return 0.0;
    }
    return Math.max(0.0, Math.min(1.0, value));
  }

  private static String truncate(String text, int maxLen) {
    if (text == null) {
      return "";
    }
    String clean = text.strip();
    return clean.length() <= maxLen ? clean : clean.substring(0, maxLen);
  }

  private static String normalizeBaseUrl(String raw) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    return raw.strip().replaceAll("/+$", "");
  }

  public record ScholarProfileSnippet(
      String id,
      String name,
      List<String> affiliations,
      List<String> topics,
      List<String> sampleTitles,
      String orcid) {}

  public record DisambiguationInput(
      String candidateId, ScholarProfileSnippet left, ScholarProfileSnippet right) {}

  public record HotspotItem(String keyword, long count, Integer peakYear) {}

  public record HotspotSummaryInput(
      String dataNature, Integer yearFrom, Integer yearTo, List<HotspotItem> keywords) {}

  public record OcrSuggestion(
      String claimId,
      String evidenceId,
      String provider,
      boolean advisoryOnly,
      int lineCount,
      double averageConfidence,
      boolean scholarNameMatched,
      List<String> matchedKeywords,
      String extractedText,
      Instant generatedAt,
      String disclaimer) {}

  public record DisambiguationSuggestion(
      String candidateId,
      String provider,
      String model,
      boolean advisoryOnly,
      String recommendation,
      double confidence,
      String reasoning,
      List<String> matchedSignals,
      List<String> conflictSignals,
      Instant generatedAt,
      String disclaimer) {}

  public record HotspotSummarySuggestion(
      String provider,
      String model,
      boolean advisoryOnly,
      String summary,
      List<String> highlights,
      List<String> citedKeywords,
      Instant generatedAt,
      String disclaimer) {}
}
