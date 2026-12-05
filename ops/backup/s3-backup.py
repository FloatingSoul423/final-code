"""Upload, verify, and download CognitaNexus PostgreSQL backups via S3-compatible storage (OCI SigV4, path-style)."""

import argparse
from datetime import datetime, timezone
import hashlib
import hmac
import json
from pathlib import Path
import platform
import sys
from urllib.error import HTTPError
from urllib.parse import quote, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
import uuid


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def load_env(env_file: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not env_file.is_file():
        return values
    for raw in env_file.read_text(encoding="utf-8-sig").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, val = line.partition("=")
        key = key.strip()
        val = val.strip()
        if len(val) >= 2 and val[0] == val[-1] and val[0] in "'\"":
            val = val[1:-1]
        if key.startswith("S3_"):
            values[key] = val
    return values


def _hmac(key: bytes, msg: str) -> bytes:
    return hmac.new(key, msg.encode("utf-8"), hashlib.sha256).digest()


def _signing_key(secret: str, date_stamp: str, region: str) -> bytes:
    k_date = _hmac(("AWS4" + secret).encode("utf-8"), date_stamp)
    k_region = _hmac(k_date, region)
    k_service = _hmac(k_region, "s3")
    return _hmac(k_service, "aws4_request")


def s3_request(
    cfg: dict[str, str],
    method: str,
    key: str,
    body: bytes = b"",
    content_type: str | None = None,
    timeout: int = 120,
) -> tuple[int, bytes]:
    endpoint = cfg["S3_ENDPOINT"].rstrip("/")
    parsed = urlsplit(endpoint)
    if parsed.scheme not in {"https", "http"} or not parsed.hostname:
        raise ValueError("Invalid S3_ENDPOINT")
    if parsed.scheme == "http" and parsed.hostname not in {"127.0.0.1", "localhost"}:
        raise ValueError("Remote S3_ENDPOINT must use HTTPS")

    bucket = cfg["S3_BUCKET"].strip()
    region = cfg["S3_REGION"].strip()
    access_key = cfg["S3_ACCESS_KEY"].strip()
    secret_key = cfg["S3_SECRET_KEY"].strip()
    if not all([bucket, region, access_key, secret_key]):
        raise ValueError("S3_ENDPOINT, S3_REGION, S3_BUCKET, S3_ACCESS_KEY and S3_SECRET_KEY are required")

    encoded_key = "/".join(quote(seg, safe="-_.~") for seg in key.split("/") if seg)
    canonical_uri = f"/{quote(bucket, safe='-_.~')}/{encoded_key}"
    url = endpoint + canonical_uri
    host = parsed.netloc
    now = datetime.now(timezone.utc)
    amz_date = now.strftime("%Y%m%dT%H%M%SZ")
    date_stamp = now.strftime("%Y%m%d")
    payload_hash = hashlib.sha256(body).hexdigest()

    headers: dict[str, str] = {
        "host": host,
        "x-amz-content-sha256": payload_hash,
        "x-amz-date": amz_date,
    }
    if content_type:
        headers["content-type"] = content_type
    sorted_keys = sorted(headers)
    canonical_headers = "".join(f"{k}:{headers[k]}\n" for k in sorted_keys)
    signed_headers = ";".join(sorted_keys)
    canonical_request = "\n".join(
        [method, canonical_uri, "", canonical_headers, signed_headers, payload_hash]
    )
    scope = f"{date_stamp}/{region}/s3/aws4_request"
    string_to_sign = "\n".join(
        [
            "AWS4-HMAC-SHA256",
            amz_date,
            scope,
            hashlib.sha256(canonical_request.encode("utf-8")).hexdigest(),
        ]
    )
    signature = hmac.new(
        _signing_key(secret_key, date_stamp, region),
        string_to_sign.encode("utf-8"),
        hashlib.sha256,
    ).hexdigest()
    auth = (
        f"AWS4-HMAC-SHA256 Credential={access_key}/{scope}, "
        f"SignedHeaders={signed_headers}, Signature={signature}"
    )

    req_headers = {
        "x-amz-date": amz_date,
        "x-amz-content-sha256": payload_hash,
        "Authorization": auth,
    }
    if content_type:
        req_headers["Content-Type"] = content_type
    req = Request(url, data=body if method == "PUT" else None, headers=req_headers, method=method)
    opener = build_opener(NoRedirect)
    try:
        with opener.open(req, timeout=timeout) as resp:
            return resp.status, resp.read()
    except HTTPError as exc:
        return exc.code, exc.read()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def cmd_check(cfg: dict[str, str], prefix: str) -> int:
    probe_key = f"{prefix.strip('/')}/_healthcheck/{uuid.uuid4().hex}.txt"
    payload = b"cognitanexus-s3-probe\n"
    put_status, _ = s3_request(cfg, "PUT", probe_key, payload, "text/plain")
    if not (200 <= put_status < 300):
        print(f"S3 PUT probe failed with HTTP {put_status}", file=sys.stderr)
        return 1
    get_status, fetched = s3_request(cfg, "GET", probe_key)
    del_status, _ = s3_request(cfg, "DELETE", probe_key)
    if get_status != 200 or fetched != payload:
        print(f"S3 GET probe mismatch (HTTP {get_status})", file=sys.stderr)
        return 1
    if del_status not in {200, 204}:
        print(f"S3 DELETE probe returned HTTP {del_status}", file=sys.stderr)
        return 1
    print(json.dumps({"ok": True, "bucket": cfg["S3_BUCKET"], "prefix": prefix.strip("/"), "probeCleaned": True}))
    return 0


def cmd_upload(cfg: dict[str, str], backup_dir: Path, prefix: str, outbox_rev: int | None, published_rev: int | None) -> int:
    manifest_txt = backup_dir / "manifest.txt"
    if not manifest_txt.is_file():
        raise ValueError(f"Missing manifest.txt in {backup_dir}")
    stamp = backup_dir.name
    base_prefix = f"{prefix.strip('/')}/{stamp}"
    files = []
    for path in sorted(backup_dir.iterdir()):
        if not path.is_file():
            continue
        data = path.read_bytes()
        digest = hashlib.sha256(data).hexdigest()
        s3_key = f"{base_prefix}/{path.name}"
        status, _ = s3_request(cfg, "PUT", s3_key, data, "application/octet-stream")
        if not (200 <= status < 300):
            raise RuntimeError(f"Upload failed for {path.name}: HTTP {status}")
        files.append({"name": path.name, "sizeBytes": len(data), "sha256": digest, "s3Key": s3_key})

    summary = {
        "schemaVersion": "1.0.0",
        "stamp": stamp,
        "uploadedAt": datetime.now(timezone.utc).isoformat(),
        "sourceArch": platform.machine(),
        "outboxRevision": outbox_rev,
        "publishedRevision": published_rev,
        "files": files,
    }
    meta_key = f"{base_prefix}/s3-manifest.json"
    meta_bytes = (json.dumps(summary, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    status, _ = s3_request(cfg, "PUT", meta_key, meta_bytes, "application/json")
    if not (200 <= status < 300):
        raise RuntimeError(f"Upload failed for s3-manifest.json: HTTP {status}")
    print(json.dumps({"uploaded": True, "manifestKey": meta_key, "fileCount": len(files)}))
    return 0


def cmd_download(cfg: dict[str, str], stamp: str, target_dir: Path, prefix: str) -> int:
    base_prefix = f"{prefix.strip('/')}/{stamp.strip('/')}"
    meta_key = f"{base_prefix}/s3-manifest.json"
    status, raw = s3_request(cfg, "GET", meta_key)
    if status != 200:
        raise RuntimeError(f"Unable to download {meta_key}: HTTP {status}")
    summary = json.loads(raw.decode("utf-8"))
    target_dir.mkdir(parents=True, exist_ok=True)
    (target_dir / "s3-manifest.json").write_bytes(raw)
    for entry in summary["files"]:
        status, content = s3_request(cfg, "GET", entry["s3Key"])
        if status != 200:
            raise RuntimeError(f"Unable to download {entry['s3Key']}: HTTP {status}")
        actual_sha = hashlib.sha256(content).hexdigest()
        if actual_sha != entry["sha256"] or len(content) != entry["sizeBytes"]:
            raise RuntimeError(f"Checksum mismatch for {entry['name']}")
        dest = (target_dir / Path(entry["name"]).name).resolve()
        if dest.parent != target_dir.resolve():
            raise RuntimeError(f"Invalid filename in manifest: {entry['name']}")
        dest.write_bytes(content)
    print(json.dumps({
        "downloaded": True,
        "targetDir": str(target_dir),
        "sourceArch": summary.get("sourceArch"),
        "outboxRevision": summary.get("outboxRevision"),
        "publishedRevision": summary.get("publishedRevision"),
        "verifiedFiles": len(summary["files"]),
    }))
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env-file", type=Path, default=Path(".env"))
    parser.add_argument("--prefix", default="backups")
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("check")
    up = sub.add_parser("upload")
    up.add_argument("backup_dir", type=Path)
    up.add_argument("--outbox-revision", type=int, default=None)
    up.add_argument("--published-revision", type=int, default=None)
    dl = sub.add_parser("download")
    dl.add_argument("stamp")
    dl.add_argument("target_dir", type=Path)
    args = parser.parse_args()

    cfg = load_env(args.env_file)
    if args.cmd == "check":
        return cmd_check(cfg, args.prefix)
    if args.cmd == "upload":
        return cmd_upload(cfg, args.backup_dir, args.prefix, args.outbox_revision, args.published_revision)
    return cmd_download(cfg, args.stamp, args.target_dir, args.prefix)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(str(exc), file=sys.stderr)
        raise SystemExit(1)
