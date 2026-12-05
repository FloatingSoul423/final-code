package com.cognitanexus.core.portal.api;

import com.cognitanexus.core.platform.security.ActorContextHolder;
import com.cognitanexus.core.platform.web.ApiResponse;
import com.cognitanexus.core.platform.web.TraceIdHolder;
import com.cognitanexus.core.portal.application.AiReviewAssistService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 审核与治理 AI 辅助端点（仅返回带来源与 advisoryOnly 标记的建议）。 */
@RestController
@RequestMapping("/api/v1/admin/core/ai")
public class AiReviewAssistController {

  private final AiReviewAssistService assist;

  public AiReviewAssistController(AiReviewAssistService assist) {
    this.assist = assist;
  }

  @PostMapping("/claims/{claimId}/evidence/{evidenceId}/ocr")
  public ResponseEntity<ApiResponse<AiReviewAssistService.OcrSuggestion>> ocrClaimEvidence(
      @PathVariable String claimId,
      @PathVariable String evidenceId,
      @RequestParam(required = false) String expectedScholarName) {
    return ResponseEntity.ok(
        ApiResponse.ok(
            assist.extractClaimEvidence(
                ActorContextHolder.currentOrNull(), claimId, evidenceId, expectedScholarName),
            TraceIdHolder.current()));
  }

  @PostMapping("/disambiguate")
  public ResponseEntity<ApiResponse<AiReviewAssistService.DisambiguationSuggestion>> disambiguate(
      @RequestBody AiReviewAssistService.DisambiguationInput input) {
    return ResponseEntity.ok(
        ApiResponse.ok(
            assist.assistDisambiguation(ActorContextHolder.currentOrNull(), input),
            TraceIdHolder.current()));
  }

  @PostMapping("/hotspot-summary")
  public ResponseEntity<ApiResponse<AiReviewAssistService.HotspotSummarySuggestion>> hotspotSummary(
      @RequestBody AiReviewAssistService.HotspotSummaryInput input) {
    return ResponseEntity.ok(
        ApiResponse.ok(
            assist.summarizeHotspots(ActorContextHolder.currentOrNull(), input),
            TraceIdHolder.current()));
  }
}
