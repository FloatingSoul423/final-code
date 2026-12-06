package com.cognitanexus.core.portal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.cognitanexus.core.platform.audit.AuditRecorder;
import com.cognitanexus.core.platform.security.ActorContext;
import com.cognitanexus.core.platform.security.RoleNames;
import com.cognitanexus.core.portal.domain.ClaimEvidence;
import com.cognitanexus.core.portal.domain.ClaimRequest;
import com.cognitanexus.sharedkernel.AccountId;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AiReviewAssistServiceTest {

  @Mock PortalRepositories.ClaimRequestRepository claims;
  @Mock EvidenceStorage evidenceStorage;
  @Mock AuditRecorder audit;

  private HttpServer server;
  private String baseUrl;
  private final ObjectMapper json = new ObjectMapper();

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/ocr",
        exchange -> {
          byte[] resp =
              """
              {"lines":[
                {"text":"在职证明","confidence":0.98},
                {"text":"兹证明 张三 为清华大学计算机学院教授","confidence":0.94}
              ]}
              """
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, resp.length);
          exchange.getResponseBody().write(resp);
          exchange.close();
        });
    server.createContext(
        "/api/generate",
        exchange -> {
          String req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          String innerJson =
              req.contains("热点")
                  ? "{\"summary\":\"图神经网络与大模型推理持续升温。\",\"highlights\":[\"图检索增长显著\"],\"citedKeywords\":[\"Graph RAG\"]}"
                  : "{\"recommendation\":\"LIKELY_SAME\",\"confidence\":0.86,\"reasoning\":\"机构与主题高度一致\",\"matchedSignals\":[\"同一机构\"],\"conflictSignals\":[]}";
          byte[] resp =
              json.writeValueAsBytes(java.util.Map.of("response", innerJson, "done", true));
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, resp.length);
          exchange.getResponseBody().write(resp);
          exchange.close();
        });
    server.start();
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  private static ActorContext reviewer() {
    return new ActorContext(
        new AccountId("acc_rev"), "rev", "Reviewer", Set.of(RoleNames.REVIEWER), 1L);
  }

  private static ActorContext regularUser() {
    return new ActorContext(new AccountId("acc_usr"), "usr", "User", Set.of(RoleNames.USER), 1L);
  }

  @Test
  void extractsAdvisoryOcrHintsAndEnforcesRoleAndDisabledGuard() {
    AiReviewAssistService disabled =
        new AiReviewAssistService(
            claims,
            evidenceStorage,
            audit,
            json,
            false,
            baseUrl,
            5000,
            false,
            baseUrl,
            "qwen",
            5000);
    assertThatThrownBy(() -> disabled.extractClaimEvidence(regularUser(), "clm_1", "ev_1", "张三"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.ACCESS_DENIED));
    assertThatThrownBy(() -> disabled.extractClaimEvidence(reviewer(), "clm_1", "ev_1", "张三"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));

    AiReviewAssistService enabled =
        new AiReviewAssistService(
            claims,
            evidenceStorage,
            audit,
            json,
            true,
            baseUrl,
            5000,
            true,
            baseUrl,
            "qwen2.5:7b",
            5000);
    when(claims.findClaimById("clm_1"))
        .thenReturn(
            Optional.of(
                new ClaimRequest(
                    "clm_1",
                    "acc_app",
                    "sch_1",
                    ClaimRequest.Status.PENDING_REVIEW,
                    "proof",
                    Instant.now(),
                    null,
                    null,
                    null,
                    null,
                    1L)));
    when(claims.findEvidence("ev_1"))
        .thenReturn(
            Optional.of(
                new ClaimEvidence(
                    "ev_1", "clm_1", "evd_1.png", "sha256:abc", "image/png", 128L, Instant.now())));
    when(evidenceStorage.read("evd_1.png")).thenReturn(new byte[] {1, 2, 3, 4});

    var ocr = enabled.extractClaimEvidence(reviewer(), "clm_1", "ev_1", "张三");
    assertThat(ocr.advisoryOnly()).isTrue();
    assertThat(ocr.provider()).isEqualTo("RapidOCR");
    assertThat(ocr.scholarNameMatched()).isTrue();
    assertThat(ocr.matchedKeywords()).contains("在职证明", "教授", "大学");
    assertThat(ocr.averageConfidence()).isBetween(0.95, 0.97);
  }

  @Test
  void generatesAdvisoryDisambiguationAndHotspotSummaryViaOllama() {
    AiReviewAssistService enabled =
        new AiReviewAssistService(
            claims,
            evidenceStorage,
            audit,
            json,
            false,
            baseUrl,
            5000,
            true,
            baseUrl,
            "qwen2.5:7b",
            5000);

    var dis =
        enabled.assistDisambiguation(
            reviewer(),
            new AiReviewAssistService.DisambiguationInput(
                "cand_1",
                new AiReviewAssistService.ScholarProfileSnippet(
                    "sch_1",
                    "Zhang San",
                    List.of("Tsinghua"),
                    List.of("Graph"),
                    List.of("P1"),
                    null),
                new AiReviewAssistService.ScholarProfileSnippet(
                    "sch_2",
                    "San Zhang",
                    List.of("Tsinghua"),
                    List.of("Graph"),
                    List.of("P2"),
                    null)));
    assertThat(dis.advisoryOnly()).isTrue();
    assertThat(dis.recommendation()).isEqualTo("LIKELY_SAME");
    assertThat(dis.matchedSignals()).containsExactly("同一机构");

    var hotspot =
        enabled.summarizeHotspots(
            reviewer(),
            new AiReviewAssistService.HotspotSummaryInput(
                "REAL",
                2023,
                2025,
                List.of(new AiReviewAssistService.HotspotItem("Graph RAG", 120, 2025))));
    assertThat(hotspot.advisoryOnly()).isTrue();
    assertThat(hotspot.citedKeywords()).containsExactly("Graph RAG");
    assertThat(hotspot.summary()).contains("图神经网络");
  }
}
