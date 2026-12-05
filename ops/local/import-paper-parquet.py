"""Validate a data-team paper batch and optionally deliver it through Core source intake."""

from argparse import ArgumentParser
from collections import Counter, defaultdict
from datetime import date, datetime
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import sys
from tempfile import TemporaryDirectory
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

import pyarrow.parquet as pq


IDENTITY = ("sourceCode", "sourceRecordId")
NEEDED = {
    "papers": (*IDENTITY, "titleRaw", "fetchedAt", "contentFingerprint"),
    "paper_identifiers": (*IDENTITY, "idType", "idRaw", "idNormalized"),
    "authorships": (*IDENTITY, "authorSlot", "authorNameRaw"),
    "affiliations": (*IDENTITY, "authorSlot", "affiliationSlot"),
    "subjects": (*IDENTITY, "subjectKind", "labelRaw"),
    "locations": (*IDENTITY, "locationSlot", "isOpenAccess", "fullTextUrl", "licenseCode"),
    "citation_observations": (*IDENTITY, "observedAt", "citedByCount"),
}
TABLES = frozenset(NEEDED) | {"references", "rejected"}
NATURES = {"REAL", "SIMULATED", "MIXED"}
MAX_BODY = 2 * 1024 * 1024
MAX_RECORDS = 100


def nonnegative(value, label):
    if type(value) is not int or value < 0:
        raise ValueError(f"Invalid {label}")
    return value


def json_bytes(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
                      allow_nan=False).encode("utf-8")


def read_manifest(path):
    manifest = json.loads(path.read_text(encoding="utf-8"))
    if manifest.get("schemaVersion") != "1.0.0" or manifest.get("mainTable", "papers") != "papers":
        raise ValueError("Expected the paper contract schemaVersion 1.0.0")
    if manifest.get("status") not in {"COMPLETED", "STOPPED_TARGET"}:
        raise ValueError("The paper batch is still mutable")
    if manifest.get("dataNature") not in NATURES:
        raise ValueError("The batch must declare REAL, SIMULATED or MIXED")
    if not isinstance(manifest.get("batchId"), str) or not manifest["batchId"].strip():
        raise ValueError("Missing batchId")
    sources = manifest["sources"]
    if not sources or any(not isinstance(source, str) or not source for source in sources):
        raise ValueError("Missing or invalid sources")

    groups = defaultdict(dict)
    totals = Counter()
    sizes = Counter()
    root = path.parent.resolve()
    for item in manifest["shards"]:
        table = item["table"]
        relative = Path(item["path"])
        if (table not in TABLES or len(relative.parts) != 2 or relative.parts[0] != table
                or relative.suffix != ".parquet" or relative.stem in groups and table in groups[relative.stem]):
            raise ValueError(f"Invalid or duplicate manifest entry: {relative}")
        resolved = (root / relative).resolve()
        if resolved != root / relative:
            raise ValueError(f"Manifest entry escapes its declared path: {relative}")
        if not re.fullmatch(r"[a-fA-F0-9]{64}", item["sha256"]):
            raise ValueError(f"Invalid SHA-256 for {relative}")
        totals[table] += nonnegative(item["rows"], "shard rows")
        sizes[table] += nonnegative(item["sizeBytes"], "shard bytes")
        groups[relative.stem][table] = (resolved, item)

    counts = manifest["counts"]
    if (totals != Counter(counts["byTableRows"]) or sizes != Counter(counts["byTableBytes"])
            or totals["papers"] != counts["acceptedPapers"]
            or totals["rejected"] != counts["rejectedRecords"]
            or sum(totals[t] for t in TABLES - {"rejected"}) != counts["totalContractRows"]
            or sum(sizes.values()) != counts["totalSizeBytes"]):
        raise ValueError("Manifest totals do not match the shard inventory")
    if not groups or any("papers" not in group for group in groups.values()):
        raise ValueError("Each shard group must contain a papers partition")
    return manifest, groups


def verify_shard(table, path, item):
    if path.stat().st_size != item["sizeBytes"]:
        raise ValueError(f"Shard byte count mismatch: {path.name}")
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    if digest.hexdigest() != item["sha256"].lower():
        raise ValueError(f"Shard checksum mismatch: {path.name}")
    shard = pq.ParquetFile(path)
    try:
        if shard.metadata.num_rows != item["rows"]:
            raise ValueError(f"Shard row count mismatch: {path.name}")
        if not set(NEEDED.get(table, IDENTITY)).issubset(shard.schema_arrow.names):
            raise ValueError(f"Missing {table} contract columns in {path.name}")
        for index in range(shard.metadata.num_row_groups):
            group = shard.metadata.row_group(index)
            if any(group.column(col).compression != "ZSTD" for col in range(group.num_columns)):
                raise ValueError(f"Unexpected Parquet codec in {path.name}")
    finally:
        shard.close()


def shard_rows(path):
    with pq.ParquetFile(path) as shard:
        for batch in shard.iter_batches(batch_size=4096):
            yield from batch.to_pylist()


def iso(value):
    return value.isoformat() if isinstance(value, datetime) else value


def iso_local_date(value):
    if isinstance(value, date) and not isinstance(value, datetime):
        return value.isoformat()
    if isinstance(value, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}", value.strip()):
        try:
            return date.fromisoformat(value.strip()).isoformat()
        except ValueError:
            return None
    return None


def keep_values(mapping):
    return {name: value for name, value in mapping.items() if value is not None and value != ""}


def source_location(locations):
    for item in sorted(locations, key=lambda row: row["locationSlot"]):
        if item["isOpenAccess"] is not True or not item["licenseCode"] or not item["fullTextUrl"]:
            continue
        try:
            url = urlsplit(item["fullTextUrl"])
            if url.scheme == "https" and url.hostname and not url.username and not url.password:
                return {"fullTextOpenAccess": True, "fullTextUrl": item["fullTextUrl"],
                        "fullTextLicense": item["licenseCode"]}
        except ValueError:
            continue
    return {}


def authorships(authors, affiliations):
    by_slot = defaultdict(list)
    for item in sorted(affiliations, key=lambda row: row["affiliationSlot"]):
        by_slot[item["authorSlot"]].append(item)
    for author in sorted(authors, key=lambda row: row["authorSlot"]):
        linked = by_slot[author["authorSlot"]]
        yield keep_values({
            "name": author["authorNameRaw"], "order": author.get("authorOrder"),
            "orcid": author.get("orcid") if author.get("orcidAuthenticated") is True else None,
            "openAlexId": author.get("openAlexAuthorId"),
            "organizations": list(dict.fromkeys(
                (link.get("institutionName") or link.get("affiliationRaw")) for link in linked
                if link.get("institutionName") or link.get("affiliationRaw")
            )),
        })


def payload_for(paper, sides):
    dois = {item["idNormalized"] for item in sides["paper_identifiers"]
            if item["idType"].upper() == "DOI" and item["idNormalized"]}
    citation = max(sides["citation_observations"], key=lambda row: row["observedAt"], default=None)
    payload = keep_values({
        "kind": "PAPER", "title": paper["titleRaw"],
        "doi": next(iter(dois)) if len(dois) == 1 else None,
        "venue": paper.get("venueName"), "publicationYear": paper.get("publicationYear"),
        "publishedDate": paper.get("publishedDate"), "preprintStatus": paper.get("preprintStatus"),
        "abstractText": paper.get("abstractText"),
        "authors": list(authorships(sides["authorships"], sides["affiliations"])),
        "topics": sorted({item["labelRaw"] for item in sides["subjects"] if item["labelRaw"]}),
        "sourceCategory": paper.get("sourceTypeRaw"),
    })
    if citation and citation["citedByCount"] is not None:
        payload.update(citationCount=citation["citedByCount"], citationSource=paper["sourceCode"])
    return payload | source_location(sides["locations"])


def contract_records(group, temp_dir, manifest):
    # File stems intentionally identify groups in all producer partitions. Disk staging holds one
    # group at a time so a 100-million-record release does not grow the Python heap with the input.
    with TemporaryDirectory(prefix="cn-paper-", dir=temp_dir) as work_dir:
        db = sqlite3.connect(Path(work_dir) / "sides.sqlite")
        try:
            db.execute("CREATE TABLE side (source TEXT, id TEXT, kind TEXT, payload TEXT)")
            db.execute("CREATE INDEX by_paper ON side(source, id)")
            db.execute("CREATE TABLE seen (source TEXT, id TEXT, PRIMARY KEY (source, id)) WITHOUT ROWID")
            for table, (path, _) in group.items():
                if table == "papers" or table not in NEEDED:
                    continue
                db.executemany("INSERT INTO side VALUES (?,?,?,?)", (
                    (row["sourceCode"], row["sourceRecordId"], table,
                     json_bytes({k: iso(v) for k, v in row.items() if k not in IDENTITY}).decode("utf-8"))
                    for row in shard_rows(path)
                ))
            papers = group["papers"][0]
            for paper in shard_rows(papers):
                source, record_id = (paper[name] for name in IDENTITY)
                if source not in manifest["sources"] or not record_id or not paper["titleRaw"].strip():
                    raise ValueError("Main row has missing identity or an undeclared source")
                db.execute("INSERT INTO seen VALUES (?,?)", (source, record_id))
            db.commit()
            orphan = db.execute("""
                SELECT 1 FROM side s LEFT JOIN seen p ON p.source=s.source AND p.id=s.id
                WHERE p.id IS NULL LIMIT 1
                """).fetchone()
            if orphan:
                raise ValueError("A related record does not belong to this group of papers")

            for paper in shard_rows(papers):
                source, record_id = (paper[name] for name in IDENTITY)
                sides = defaultdict(list)
                for kind, raw in db.execute("SELECT kind,payload FROM side WHERE source=? AND id=? ORDER BY rowid",
                                            (source, record_id)):
                    sides[kind].append(json.loads(raw))
                payload = payload_for(paper, sides)
                fingerprint = hashlib.sha256(json_bytes([paper["contentFingerprint"], payload])).hexdigest()
                yield source, keep_values({
                    "sourceRecordId": record_id, "contentFingerprint": fingerprint,
                    "dataNature": manifest["dataNature"], "payload": payload,
                    "fetchedAt": iso(paper["fetchedAt"]), "sourceUpdatedAt": iso(paper.get("sourceUpdatedAt")),
                    "sourcePublishedAt": iso_local_date(paper.get("publishedDate")),
                })
        finally:
            db.close()


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def deliver(url, token, body, expected):
    request = Request(url, data=body, headers={"Content-Type": "application/json",
                      "X-Service-Name": "ingestion", "X-Service-Token": token})
    opener = build_opener(NoRedirect)
    for attempt in range(3):
        try:
            with opener.open(request, timeout=30) as response:
                envelope = json.load(response)
                receipt = envelope.get("data", {})
                if (response.status != 202 or envelope.get("code") != "OK"
                        or receipt.get("received") != expected):
                    raise ValueError("Unexpected Core source receipt")
                statuses = Counter({k: nonnegative(receipt.get(k), k)
                                    for k in ("accepted", "attached", "duplicate", "rejected")})
                if sum(statuses.values()) != expected:
                    raise ValueError("Core receipt counters do not reconcile")
                return statuses
        except HTTPError as error:
            if error.code not in {429, 502, 503, 504} or attempt == 2:
                raise ValueError(f"Core source intake returned HTTP {error.code}") from None
            retry = error.headers.get("Retry-After", "")
            delay = int(retry) if retry.isdecimal() else 2 ** attempt
            if delay > 30:
                raise ValueError("Core requested an extended retry interval") from None
        except (TimeoutError, URLError):
            if attempt == 2:
                raise ValueError("Core source intake remained unavailable") from None
            delay = 2 ** attempt
        time.sleep(delay)


def process_group(manifest, label, group, args, versions, token, progress):
    for table, (path, item) in group.items():
        verify_shard(table, path, item)
    counts = Counter()
    buffers = defaultdict(list)
    sizes = Counter()

    def flush(source):
        records = buffers[source]
        if not records:
            return
        identifier = hashlib.sha256(json_bytes([manifest["batchId"], label, source, records])).hexdigest()
        body = json_bytes({"sourceCode": source, "configVersion": versions.get(source, "validation"),
                           "batchId": "parquet-" + identifier[:32], "records": records})
        if len(body) > MAX_BODY:
            raise ValueError("A Core request exceeds its 2 MiB limit")
        counts["validated"] += len(records)
        if args.core_url:
            counts.update(deliver(args.core_url, token, body, len(records)))
        records.clear()
        sizes[source] = 0

    for source, record in contract_records(group, args.scratch_dir, manifest):
        size = len(json_bytes(record)) + 1
        if buffers[source] and (sizes[source] + size >= MAX_BODY - 1024
                                or len(buffers[source]) >= MAX_RECORDS):
            flush(source)
        buffers[source].append(record)
        sizes[source] += size
    for source in buffers:
        flush(source)
    if counts["validated"] != group["papers"][1]["rows"]:
        raise ValueError(f"Primary row count differs after mapping group {label}")
    if counts["rejected"]:
        raise ValueError(f"Core rejected {counts['rejected']} records in {label}; this group remains resumable")
    if progress is not None:
        with progress:
            progress.execute("INSERT INTO checkpoint VALUES (?,?,?)", (
                label, args.run_key, json_bytes(dict(counts)).decode("utf-8"),
            ))
    return counts


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--group", action="append", help="Limit to named shard stems")
    parser.add_argument("--scratch-dir", type=Path)
    parser.add_argument("--core-url", help="Explicit address of Core, e.g. http://127.0.0.1:8081")
    parser.add_argument("--source", action="append", default=[], help="Existing Core source code and version as CODE=VERSION")
    parser.add_argument("--checkpoint", type=Path, help="Local SQLite file for completed groups in apply mode")
    args = parser.parse_args()
    manifest, groups = read_manifest(args.manifest)
    labels = sorted(set(args.group or groups))
    if not set(labels).issubset(groups):
        parser.error("Unknown shard group")
    versions = dict(item.split("=", 1) for item in args.source)
    token = os.environ.get("CN_INGESTION_SERVICE_TOKEN")
    progress = None
    if args.core_url:
        address = urlsplit(args.core_url)
        if (address.scheme not in {"http", "https"} or not address.hostname or address.username
                or address.password or address.query or address.fragment or address.path not in {"", "/"}
                or (address.scheme == "http" and address.hostname not in {"localhost", "127.0.0.1", "::1"})):
            parser.error("Use loopback HTTP or an explicit HTTPS Core origin")
        if not token or not args.checkpoint or not all(versions.get(s) for s in manifest["sources"]):
            parser.error("Apply mode requires the ingestion token, checkpoint file and all Core source versions")
        args.core_url = args.core_url.rstrip("/") + "/internal/v1/source-records"
        args.run_key = hashlib.sha256(json_bytes([manifest, args.core_url, versions])).hexdigest()
        progress = sqlite3.connect(args.checkpoint)
        progress.execute("CREATE TABLE IF NOT EXISTS checkpoint (shard TEXT, run TEXT, counts TEXT, PRIMARY KEY(shard,run))")
        progress.commit()
    total = Counter()
    try:
        for label in labels:
            saved = progress.execute("SELECT counts FROM checkpoint WHERE shard=? AND run=?",
                                     (label, args.run_key)).fetchone() if progress is not None else None
            total.update(json.loads(saved[0]) if saved else process_group(manifest, label, groups[label], args, versions, token, progress))
    finally:
        if progress is not None:
            progress.close()
    print(json.dumps({"batchId": manifest["batchId"], "groups": len(labels),
                      "mode": "core-intake" if args.core_url else "validate", **total}, ensure_ascii=False))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, sqlite3.Error) as error:
        sys.exit(str(error))
