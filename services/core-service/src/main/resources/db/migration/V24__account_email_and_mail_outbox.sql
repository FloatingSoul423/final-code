-- =============================================================================
-- CognitaNexus core-service 迁移 V24
-- 账号已验证邮箱绑定与事务后异步邮件投递队列（QQ SMTP 认领回执）
-- 依据：ADR-006 §4（SMTP 从事务后持久任务投递，压测用关闭模式；先确定收件人绑定契约）
-- =============================================================================

ALTER TABLE iam_account
    ADD COLUMN IF NOT EXISTS email             text,
    ADD COLUMN IF NOT EXISTS email_norm        text,
    ADD COLUMN IF NOT EXISTS email_verified_at timestamptz;

CREATE UNIQUE INDEX IF NOT EXISTS uk_iam_account_email_verified
    ON iam_account (email_norm)
    WHERE email_verified_at IS NOT NULL;

COMMENT ON COLUMN iam_account.email IS '账号已验证的收件邮箱原文，用于认领审核回执；未验证前不写入';
COMMENT ON COLUMN iam_account.email_verified_at IS '邮箱验证通过时刻；非空才允许作为异步邮件回执收件人';

CREATE TABLE IF NOT EXISTS iam_email_verification (
    id          text        PRIMARY KEY,
    account_id  text        NOT NULL REFERENCES iam_account (id) ON DELETE CASCADE,
    email       text        NOT NULL,
    email_norm  text        NOT NULL,
    code_hash   text        NOT NULL,
    expires_at  timestamptz NOT NULL,
    attempts    integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    consumed_at timestamptz,
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_iam_email_verification_account
    ON iam_email_verification (account_id, created_at DESC);

COMMENT ON TABLE iam_email_verification IS '邮箱绑定一次性验证码记录；仅存 SHA-256 哈希，不保存明文验证码';

CREATE TABLE IF NOT EXISTS core_email_outbox (
    id              text        PRIMARY KEY,
    account_id      text        NOT NULL REFERENCES iam_account (id) ON DELETE CASCADE,
    recipient_email text        NOT NULL,
    template_kind   text        NOT NULL,
    subject         text        NOT NULL,
    body_text       text        NOT NULL,
    ref_type        text,
    ref_id          text,
    status          text        NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'SKIPPED_DISABLED')),
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_error      text,
    created_at      timestamptz NOT NULL DEFAULT now(),
    sent_at         timestamptz
);

CREATE INDEX IF NOT EXISTS idx_core_email_outbox_due
    ON core_email_outbox (next_attempt_at, created_at)
    WHERE status = 'PENDING';

COMMENT ON TABLE core_email_outbox IS '事务内登记、提交后由后台任务通过 QQ SMTP 异步投递的邮件队列';
