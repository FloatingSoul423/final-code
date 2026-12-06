package com.cognitanexus.core.notification.application;

import com.cognitanexus.core.notification.infrastructure.EmailOutboxMapper;
import com.cognitanexus.core.platform.util.Identifiers;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 事务内邮件回执登记服务。
 *
 * <p>使用 {@link Propagation#MANDATORY}：邮件任务必须与业务状态变化同生共死，事务回滚时不留下幽灵邮件。
 */
@Service
public class EmailOutboxService {

  public static final String KIND_EMAIL_VERIFY_CODE = "EMAIL_VERIFY_CODE";
  public static final String KIND_CLAIM_DECIDED = "CLAIM_DECIDED";

  private final EmailOutboxMapper mapper;

  public EmailOutboxService(EmailOutboxMapper mapper) {
    this.mapper = mapper;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean enqueueForVerifiedAccount(
      String accountId,
      String templateKind,
      String subject,
      String bodyText,
      String refType,
      String refId) {
    if (accountId == null || accountId.isBlank()) {
      return false;
    }
    Optional<EmailOutboxMapper.AccountEmailRow> row = mapper.findAccountEmail(accountId);
    if (row.isEmpty() || row.get().emailVerifiedAt() == null || row.get().email() == null) {
      return false;
    }
    enqueueDirect(accountId, row.get().email(), templateKind, subject, bodyText, refType, refId);
    return true;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public String enqueueDirect(
      String accountId,
      String recipientEmail,
      String templateKind,
      String subject,
      String bodyText,
      String refType,
      String refId) {
    String id = Identifiers.next("eml");
    mapper.insertOutbox(
        id,
        accountId,
        SmtpMailClient.sanitizeHeader(recipientEmail, "收件人邮箱"),
        templateKind,
        SmtpMailClient.sanitizeHeader(subject, "邮件主题"),
        bodyText,
        refType,
        refId);
    return id;
  }
}
