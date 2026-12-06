package com.cognitanexus.core.notification.application;

import com.cognitanexus.core.notification.infrastructure.EmailOutboxMapper;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 事务提交后的异步邮件投递任务；SMTP 关闭时安全跳过不对外发信。 */
@Component
public class EmailOutboxWorker {

  private static final Logger log = LoggerFactory.getLogger(EmailOutboxWorker.class);
  private static final int BATCH_SIZE = 20;

  private final EmailOutboxMapper mapper;
  private final SmtpMailClient smtp;
  private final int maxAttempts;

  public EmailOutboxWorker(
      EmailOutboxMapper mapper,
      SmtpMailClient smtp,
      @Value("${cn.mail.outbox.max-attempts:5}") int maxAttempts) {
    this.mapper = mapper;
    this.smtp = smtp;
    this.maxAttempts = Math.max(maxAttempts, 1);
  }

  @Scheduled(
      fixedDelayString = "${cn.mail.outbox.poll-interval-ms:5000}",
      initialDelayString = "${cn.mail.outbox.initial-delay-ms:10000}")
  public void poll() {
    processBatch();
  }

  @Transactional
  public int processBatch() {
    Instant now = Instant.now();
    List<EmailOutboxMapper.OutboxRow> due = mapper.lockDueOutbox(now, BATCH_SIZE);
    if (due.isEmpty()) {
      return 0;
    }
    int handled = 0;
    for (EmailOutboxMapper.OutboxRow item : due) {
      if (!smtp.enabled()) {
        mapper.markSkippedDisabled(item.id());
        handled++;
        continue;
      }
      try {
        smtp.send(item.recipientEmail(), item.subject(), item.bodyText());
        mapper.markSent(item.id(), Instant.now());
      } catch (Exception ex) {
        int nextAttempts = item.attempts() + 1;
        String status = nextAttempts >= maxAttempts ? "FAILED" : "PENDING";
        long delaySeconds = 30L * (1L << Math.min(nextAttempts - 1, 6));
        String err = ex.getClass().getSimpleName() + ": " + String.valueOf(ex.getMessage());
        if (err.length() > 300) {
          err = err.substring(0, 300);
        }
        mapper.recordFailure(
            item.id(), status, nextAttempts, Instant.now().plusSeconds(delaySeconds), err);
        log.warn(
            "SMTP 投递失败 outboxId={} kind={} attempt={} status={}",
            item.id(),
            item.templateKind(),
            nextAttempts,
            status);
      }
      handled++;
    }
    return handled;
  }
}
