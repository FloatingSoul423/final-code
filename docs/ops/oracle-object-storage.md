# Oracle Object Storage S3 配置与运行说明

配置项在 `.env.example` 与 `core-service/src/main/resources/application.yml` 中均已接入。

## 1. 桶与凭据配置

1. 在 Bucket 控制台记录 Namespace、区域标识和桶名。使用 OCI 所在区域的 S3 兼容 Endpoint，例如 `https://<namespace>.compat.objectstorage.<region>.oraclecloud.com`。
2. 在用户设置的 **Customer Secret Keys** 创建 Access Key 和 Secret Key，写入本地忽略的 `.env`（绝不提交 Git）。
3. 填写 `S3_ENDPOINT`、`S3_REGION`、`S3_BUCKET`、`S3_ACCESS_KEY`、`S3_SECRET_KEY`。客户端强制开启 path-style（`/{bucket}/{key}`）与 AWS SigV4。

## 2. Core 认领材料代理（`proofs/`）

- 启用 `CN_STORAGE_S3_ENABLED=true` 后，`EvidenceStorage` 自动将认领材料写入私有桶 `proofs/<fileRef>`，下载继续走 `GET /api/v1/account/claims/evidence/{evidenceId}` 的 Core 鉴权代理，绝不暴露直链。
- 启用 `CN_CLAIM_EVIDENCE_CLEANUP_ENABLED=true` 后，`ClaimEvidenceRetentionSweeper` 定期清理已终裁（`APPROVED`/`REJECTED`）且超过 `CN_CLAIM_EVIDENCE_RETENTION_DAYS`（默认 90 天）的证明材料并记录审计事件。

## 3. 跨架构逻辑备份与恢复（`backups/`）

```bash
# 1. 非破坏性检测桶权限与 SigV4 连通性（写入临时探针并立即删除）
python ops/backup/s3-backup.py check

# 2. 上传 pg-backup.sh 生成的逻辑备份及水位清单
python ops/backup/s3-backup.py upload backups/20261205-120000 --outbox-revision 1200 --published-revision 1200

# 3. 在目标架构节点（如 x86_64 华为云）下载并校验全部文件 SHA-256，再用 pg-restore.sh 恢复对账
python ops/backup/s3-backup.py download 20261205-120000 ./restore-work/20261205-120000
bash ops/restore/pg-restore.sh --dir ./restore-work/20261205-120000
```

[OCI S3 兼容 API 配置](https://docs.oracle.com/en-us/iaas/Content/Object/Tasks/s3compatibleapi.htm) · [OCI SDK 配置示例](https://docs.oracle.com/en-us/iaas/Content/Object/Tasks/s3compatibleapi_topic-Amazon_S3_Compatibility_API_Support.htm)
