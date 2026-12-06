package com.cognitanexus.core.notification.application;

import com.cognitanexus.core.notification.infrastructure.EmailOutboxMapper;
import com.cognitanexus.core.platform.audit.AuditRecorder;
import com.cognitanexus.core.platform.security.ActorContext;
import com.cognitanexus.core.platform.util.Fingerprints;
import com.cognitanexus.core.platform.util.Identifiers;
import com.cognitanexus.sharedkernel.BusinessException;
import com.cognitanexus.sharedkernel.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 账号通知邮箱绑定与验证服务。
 *
 * <p>只有经过 6 位一次性验证码确认的邮箱才会写入 {@code iam_account.email_verified_at}，
 * 并参与认领审核结果回执投递；验证码以 SHA-256 哈希存储，限制请求频率与尝试次数。
 */
@Service
public class AccountEmailService {

  private static final Pattern EMAIL_PATTERN =
      Pattern.compile("^[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,189}\\.[A-Za-z]{2,24}$");
  private static final Duration CODE_TTL = Duration.ofMinutes(15);
  private static final Duration REQUEST_COOLDOWN = Duration.ofSeconds(60);
  private static final int MAX_VERIFY_ATTEMPTS = 5;

  private final EmailOutboxMapper mapper;
  private final EmailOutboxService outbox;
  private final SmtpMailClient smtp;
  private final AuditRecorder audit;
  private final SecureRandom random = new SecureRandom();

  public AccountEmailService(
      EmailOutboxMapper mapper,
      EmailOutboxService outbox,
      SmtpMailClient smtp,
      AuditRecorder audit) {
    this.mapper = mapper;
    this.outbox = outbox;
    this.smtp = smtp;
    this.audit = audit;
  }

  @Transactional(readOnly = true)
  public EmailStatus status(ActorContext actor) {
    requireActor(actor);
    Optional<EmailOutboxMapper.AccountEmailRow> row =
        mapper.findAccountEmail(actor.accountIdValue());
    if (row.isEmpty() || row.get().emailVerifiedAt() == null) {
      return new EmailStatus(null, false, null, smtp.enabled());
    }
    return new EmailStatus(row.get().email(), true, row.get().emailVerifiedAt(), smtp.enabled());
  }

  @Transactional
  public VerificationDispatch requestVerificationCode(ActorContext actor, String rawEmail) {
    requireActor(actor);
    String email = normalizeAndValidateEmail(rawEmail);
    String emailNorm = email.toLowerCase(Locale.ROOT);
    String accountId = actor.accountIdValue();

    if (mapper.findOtherAccountByVerifiedEmail(emailNorm, accountId).isPresent()) {
      throw BusinessException.businessRule("该邮箱已被其他账号绑定");
    }

    Instant now = Instant.now();
    Optional<EmailOutboxMapper.VerificationRow> latest = mapper.findLatestVerification(accountId);
    if (latest.isPresent()
        && latest.get().createdAt() != null
        && latest.get().createdAt().plus(REQUEST_COOLDOWN).isAfter(now)) {
      throw new BusinessException(ErrorCode.RATE_LIMITED, "验证码发送过于频繁，请 60 秒后再试");
    }

    String code = String.format("%06d", random.nextInt(1_000_000));
    String codeHash = hashCode(accountId, emailNorm, code);
    Instant expiresAt = now.plus(CODE_TTL);
    String verificationId = Identifiers.next("emv");
    mapper.insertVerification(verificationId, accountId, email, emailNorm, codeHash, expiresAt);

    String subject = "[CognitaNexus] 邮箱绑定验证码";
    String body =
        "你好，"
            + actor.displayName()
            + "：\n\n你正在为 CognitaNexus 账号绑定通知邮箱，验证码为："
            + code
            + "\n有效期 15 分钟。若非本人操作，请忽略此邮件。";
    outbox.enqueueDirect(
        accountId,
        email,
        EmailOutboxService.KIND_EMAIL_VERIFY_CODE,
        subject,
        body,
        "EMAIL_VERIFICATION",
        verificationId);

    audit.record(
        AuditRecorder.AuditEntry.of(
            actor,
            "ACCOUNT_EMAIL_CODE_REQUESTED",
            "ACCOUNT",
            accountId,
            null,
            Map.of("verificationId", verificationId, "smtpEnabled", smtp.enabled()),
            "请求绑定邮箱验证码"));
    return new VerificationDispatch(
        email,
        expiresAt,
        smtp.enabled(),
        smtp.enabled()
            ? "验证码已加入发送队列，请查收邮箱并在 15 分钟内完成验证。"
            : "当前环境未开启 SMTP 外发（SMTP_ENABLED=false），验证码任务已登记但不会外发。");
  }

  @Transactional
  public EmailStatus verifyEmail(ActorContext actor, String rawEmail, String rawCode) {
    requireActor(actor);
    String email = normalizeAndValidateEmail(rawEmail);
    String emailNorm = email.toLowerCase(Locale.ROOT);
    String code = rawCode == null ? "" : rawCode.strip();
    if (!code.matches("\\d{6}")) {
      throw BusinessException.invalidArgument("验证码必须为 6 位数字");
    }
    String accountId = actor.accountIdValue();

    EmailOutboxMapper.VerificationRow verification =
        mapper
            .findActiveVerification(accountId, emailNorm)
            .orElseThrow(() -> BusinessException.invalidArgument("验证码不存在或已失效，请重新获取"));
    Instant now = Instant.now();
    if (verification.expiresAt().isBefore(now)) {
      throw BusinessException.invalidArgument("验证码已过期，请重新获取");
    }
    if (verification.attempts() >= MAX_VERIFY_ATTEMPTS) {
      throw BusinessException.businessRule("验证码错误次数过多，请重新获取");
    }

    String expectedHash = verification.codeHash();
    String actualHash = hashCode(accountId, emailNorm, code);
    if (!MessageDigest.isEqual(
        expectedHash.getBytes(StandardCharsets.UTF_8),
        actualHash.getBytes(StandardCharsets.UTF_8))) {
      mapper.incrementVerificationAttempts(verification.id());
      throw BusinessException.invalidArgument("验证码不正确");
    }

    if (mapper.findOtherAccountByVerifiedEmail(emailNorm, accountId).isPresent()) {
      throw BusinessException.businessRule("该邮箱已被其他账号绑定");
    }
    if (mapper.consumeVerification(verification.id(), now) != 1) {
      throw BusinessException.versionConflict("验证码已被使用");
    }
    if (mapper.bindVerifiedEmail(accountId, email, emailNorm, now) != 1) {
      throw BusinessException.businessRule("当前账号状态不可绑定邮箱");
    }
    audit.record(
        AuditRecorder.AuditEntry.of(
            actor,
            "ACCOUNT_EMAIL_VERIFIED",
            "ACCOUNT",
            accountId,
            null,
            Map.of("verified", true),
            "完成账号通知邮箱验证绑定"));
    return new EmailStatus(email, true, now, smtp.enabled());
  }

  @Transactional
  public EmailStatus unbindEmail(ActorContext actor) {
    requireActor(actor);
    String accountId = actor.accountIdValue();
    mapper.clearEmail(accountId);
    audit.record(
        AuditRecorder.AuditEntry.of(
            actor, "ACCOUNT_EMAIL_UNBOUND", "ACCOUNT", accountId, null, null, "解绑账号通知邮箱"));
    return new EmailStatus(null, false, null, smtp.enabled());
  }

  static String hashCode(String accountId, String emailNorm, String code) {
    return Fingerprints.sha256Hex(accountId + "|" + emailNorm + "|" + code);
  }

  static String normalizeAndValidateEmail(String raw) {
    if (raw == null || raw.isBlank()) {
      throw BusinessException.invalidArgument("邮箱地址不能为空");
    }
    String email = raw.strip();
    if (email.length() > 254
        || email.indexOf('\r') >= 0
        || email.indexOf('\n') >= 0
        || !EMAIL_PATTERN.matcher(email).matches()) {
      throw BusinessException.invalidArgument("邮箱格式无效");
    }
    return email;
  }

  private static void requireActor(ActorContext actor) {
    if (actor == null || actor.accountId() == null) {
      throw new BusinessException(ErrorCode.AUTH_REQUIRED, "请先登录");
    }
  }

  public record EmailStatus(
      String email, boolean verified, Instant verifiedAt, boolean smtpEnabled) {}

  public record VerificationDispatch(
      String email, Instant expiresAt, boolean smtpEnabled, String note) {}
}
