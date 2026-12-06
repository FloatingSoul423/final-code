package com.cognitanexus.core.portal.application;

import com.cognitanexus.core.platform.audit.AuditRecorder;
import com.cognitanexus.core.platform.security.ActorContext;
import com.cognitanexus.core.platform.security.RoleNames;
import com.cognitanexus.core.portal.domain.ClaimEvidence;
import com.cognitanexus.core.portal.infrastructure.PortalMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 已结案认领材料的生命周期清理任务。
 *
 * <p>依据：ADR-006 §4 与 docs/ops/oracle-object-storage.md。仅清理已终裁（APPROVED / REJECTED）
 * 且超过保留天数的认领材料文件与元数据，不删除待审、补证或争议中的申请材料，并记录系统审计事件。
 */
@Component
public class ClaimEvidenceRetentionSweeper {

  private static final Logger log = LoggerFactory.getLogger(ClaimEvidenceRetentionSweeper.class);
  private static final int BATCH_LIMIT = 200;

  private final PortalMapper mapper;
  private final EvidenceStorage storage;
  private final AuditRecorder audit;
  private final boolean enabled;
  private final int retentionDays;

  public ClaimEvidenceRetentionSweeper(
      PortalMapper mapper,
      EvidenceStorage storage,
      AuditRecorder audit,
      @Value("${cn.storage.claim-evidence-cleanup-enabled:false}") boolean enabled,
      @Value("${cn.storage.claim-evidence-retention-days:90}") int retentionDays) {
    this.mapper = mapper;
    this.storage = storage;
    this.audit = audit;
    this.enabled = enabled;
    this.retentionDays = Math.max(retentionDays, 7);
  }

  @Scheduled(
      fixedDelayString = "${cn.storage.claim-evidence-cleanup-interval-ms:86400000}",
      initialDelayString = "${cn.storage.claim-evidence-cleanup-initial-delay-ms:600000}")
  public void scheduledSweep() {
    if (!enabled) {
      return;
    }
    sweepOnce();
  }

  @Transactional
  public int sweepOnce() {
    Instant cutoff = Instant.now().minus(retentionDays, ChronoUnit.DAYS);
    List<PortalMapper.EvidenceRow> expired = mapper.listExpiredEvidence(cutoff, BATCH_LIMIT);
    if (expired.isEmpty()) {
      return 0;
    }
    int removed = 0;
    for (PortalMapper.EvidenceRow row : expired) {
      ClaimEvidence evidence =
          new ClaimEvidence(
              row.id(),
              row.claimRequestId(),
              row.fileRef(),
              row.contentHash(),
              row.contentType(),
              row.sizeBytes(),
              row.createdAt());
      storage.delete(evidence.fileRef());
      removed += mapper.deleteEvidenceById(evidence.id());
    }
    if (removed > 0) {
      audit.record(
          AuditRecorder.AuditEntry.of(
              new ActorContext(null, RoleNames.SYSTEM, "系统清理任务", Set.of(), 0L),
              "CLAIM_EVIDENCE_EXPIRED_PURGED",
              "CLAIM_EVIDENCE",
              "retention-sweep",
              null,
              Map.of("purgedCount", removed, "retentionDays", retentionDays),
              "清理超过保留期的已结案认领材料"));
      log.info("已清理到期认领材料 count={} retentionDays={}", removed, retentionDays);
    }
    return removed;
  }
}
