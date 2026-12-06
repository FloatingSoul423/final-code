package com.cognitanexus.core.notification.infrastructure;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 账号邮箱绑定、验证码与异步邮件投递队列持久化。 */
@Mapper
public interface EmailOutboxMapper {

  record AccountEmailRow(String email, String emailNorm, Instant emailVerifiedAt) {}

  record VerificationRow(
      String id,
      String accountId,
      String email,
      String emailNorm,
      String codeHash,
      Instant expiresAt,
      int attempts,
      Instant consumedAt,
      Instant createdAt) {}

  record OutboxRow(
      String id,
      String accountId,
      String recipientEmail,
      String templateKind,
      String subject,
      String bodyText,
      String refType,
      String refId,
      String status,
      int attempts,
      Instant nextAttemptAt,
      String lastError,
      Instant createdAt,
      Instant sentAt) {}

  @Select(
      """
      SELECT email AS email, email_norm AS emailNorm, email_verified_at AS emailVerifiedAt
      FROM iam_account
      WHERE id = #{accountId}
      """)
  Optional<AccountEmailRow> findAccountEmail(@Param("accountId") String accountId);

  @Select(
      """
      SELECT id FROM iam_account
      WHERE email_norm = #{emailNorm} AND email_verified_at IS NOT NULL AND id <> #{excludeAccountId}
      LIMIT 1
      """)
  Optional<String> findOtherAccountByVerifiedEmail(
      @Param("emailNorm") String emailNorm, @Param("excludeAccountId") String excludeAccountId);

  @Update(
      """
      UPDATE iam_account
      SET email = #{email}, email_norm = #{emailNorm}, email_verified_at = #{verifiedAt}, updated_at = now()
      WHERE id = #{accountId} AND status = 'ACTIVE'
      """)
  int bindVerifiedEmail(
      @Param("accountId") String accountId,
      @Param("email") String email,
      @Param("emailNorm") String emailNorm,
      @Param("verifiedAt") Instant verifiedAt);

  @Update(
      """
      UPDATE iam_account
      SET email = NULL, email_norm = NULL, email_verified_at = NULL, updated_at = now()
      WHERE id = #{accountId} AND status = 'ACTIVE'
      """)
  int clearEmail(@Param("accountId") String accountId);

  @Select(
      """
      SELECT id AS id, account_id AS accountId, email AS email, email_norm AS emailNorm,
             code_hash AS codeHash, expires_at AS expiresAt, attempts AS attempts,
             consumed_at AS consumedAt, created_at AS createdAt
      FROM iam_email_verification
      WHERE account_id = #{accountId}
      ORDER BY created_at DESC
      LIMIT 1
      """)
  Optional<VerificationRow> findLatestVerification(@Param("accountId") String accountId);

  @Select(
      """
      SELECT id AS id, account_id AS accountId, email AS email, email_norm AS emailNorm,
             code_hash AS codeHash, expires_at AS expiresAt, attempts AS attempts,
             consumed_at AS consumedAt, created_at AS createdAt
      FROM iam_email_verification
      WHERE account_id = #{accountId} AND email_norm = #{emailNorm} AND consumed_at IS NULL
      ORDER BY created_at DESC
      LIMIT 1
      """)
  Optional<VerificationRow> findActiveVerification(
      @Param("accountId") String accountId, @Param("emailNorm") String emailNorm);

  @Insert(
      """
      INSERT INTO iam_email_verification
        (id, account_id, email, email_norm, code_hash, expires_at)
      VALUES
        (#{id}, #{accountId}, #{email}, #{emailNorm}, #{codeHash}, #{expiresAt})
      """)
  void insertVerification(
      @Param("id") String id,
      @Param("accountId") String accountId,
      @Param("email") String email,
      @Param("emailNorm") String emailNorm,
      @Param("codeHash") String codeHash,
      @Param("expiresAt") Instant expiresAt);

  @Update("UPDATE iam_email_verification SET attempts = attempts + 1 WHERE id = #{id}")
  int incrementVerificationAttempts(@Param("id") String id);

  @Update(
      """
      UPDATE iam_email_verification
      SET consumed_at = #{consumedAt}
      WHERE id = #{id} AND consumed_at IS NULL
      """)
  int consumeVerification(@Param("id") String id, @Param("consumedAt") Instant consumedAt);

  @Insert(
      """
      INSERT INTO core_email_outbox
        (id, account_id, recipient_email, template_kind, subject, body_text, ref_type, ref_id)
      VALUES
        (#{id}, #{accountId}, #{recipientEmail}, #{templateKind}, #{subject}, #{bodyText}, #{refType}, #{refId})
      """)
  void insertOutbox(
      @Param("id") String id,
      @Param("accountId") String accountId,
      @Param("recipientEmail") String recipientEmail,
      @Param("templateKind") String templateKind,
      @Param("subject") String subject,
      @Param("bodyText") String bodyText,
      @Param("refType") String refType,
      @Param("refId") String refId);

  @Select(
      """
      SELECT id AS id, account_id AS accountId, recipient_email AS recipientEmail,
             template_kind AS templateKind, subject AS subject, body_text AS bodyText,
             ref_type AS refType, ref_id AS refId, status AS status, attempts AS attempts,
             next_attempt_at AS nextAttemptAt, last_error AS lastError,
             created_at AS createdAt, sent_at AS sentAt
      FROM core_email_outbox
      WHERE status = 'PENDING' AND next_attempt_at <= #{now}
      ORDER BY next_attempt_at ASC, created_at ASC
      LIMIT #{limit}
      FOR UPDATE SKIP LOCKED
      """)
  List<OutboxRow> lockDueOutbox(@Param("now") Instant now, @Param("limit") int limit);

  @Update(
      """
      UPDATE core_email_outbox
      SET status = 'SENT', attempts = attempts + 1, sent_at = #{sentAt}, last_error = NULL
      WHERE id = #{id}
      """)
  int markSent(@Param("id") String id, @Param("sentAt") Instant sentAt);

  @Update(
      """
      UPDATE core_email_outbox
      SET status = 'SKIPPED_DISABLED', last_error = 'SMTP disabled'
      WHERE id = #{id} AND status = 'PENDING'
      """)
  int markSkippedDisabled(@Param("id") String id);

  @Update(
      """
      UPDATE core_email_outbox
      SET status = #{status}, attempts = #{attempts}, next_attempt_at = #{nextAttemptAt},
          last_error = #{lastError}
      WHERE id = #{id}
      """)
  int recordFailure(
      @Param("id") String id,
      @Param("status") String status,
      @Param("attempts") int attempts,
      @Param("nextAttemptAt") Instant nextAttemptAt,
      @Param("lastError") String lastError);
}
