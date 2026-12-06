"""Build a referentially-closed Kuzu projection Parquet dataset (5M slice or 100M full) via DuckDB.

Uses per-shard streaming over aligned producer shard groups (e.g. oa_0000_s00.parquet across
papers/subjects/affiliations/locations/authorships/references) so memory and temp disk stay
strictly O(1 shard) whether processing 5M papers on Oracle Cloud or 100M papers on Huawei Cloud.
"""

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import shutil
import time

import duckdb


# Exact prefix table matching KuzuUrlCodec.java (indices 1..18, longest-prefix order)
URL_PREFIX_CASES = [
    (7, "https://journals.plos.org/plosone/article/file?id="),
    (11, "https://onlinelibrary.wiley.com/doi/pdfdirect/"),
    (4, "https://www.ncbi.nlm.nih.gov/pmc/articles/"),
    (3, "https://pmc.ncbi.nlm.nih.gov/articles/"),
    (10, "https://link.springer.com/content/pdf/"),
    (9, "https://www.frontiersin.org/articles/"),
    (5, "https://europepmc.org/articles/"),
    (8, "https://www.nature.com/articles/"),
    (14, "https://openreview.net/pdf?id="),
    (13, "https://proceedings.mlr.press/"),
    (16, "https://zenodo.org/records/"),
    (12, "https://aclanthology.org/"),
    (1, "https://arxiv.org/pdf/"),
    (2, "https://arxiv.org/abs/"),
    (6, "https://www.mdpi.com/"),
    (15, "https://hal.science/"),
    (17, "https://doi.org/"),
    (18, "https://"),
]


def sql_quote(text: str) -> str:
    return "'" + text.replace("'", "''") + "'"


def compact_url_sql(col: str) -> str:
    clauses = []
    for idx, prefix in URL_PREFIX_CASES:
        clauses.append(
            f"WHEN starts_with({col}, {sql_quote(prefix)}) "
            f"THEN '@{idx}:' || substr({col}, {len(prefix) + 1})"
        )
    clauses.append(f"WHEN starts_with({col}, '@') THEN '@' || {col}")
    clauses.append(f"ELSE {col}")
    return f"CASE WHEN {col} IS NULL OR {col} = '' THEN NULL " + " ".join(clauses) + " END"


def select_shard_groups(batch_dir: Path, target_works: int) -> tuple[list[tuple[str, int]], int]:
    manifest_path = batch_dir / "manifest.json"
    if not manifest_path.is_file():
        raise FileNotFoundError(f"Missing manifest.json in {batch_dir}")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))

    paper_shards: list[tuple[str, int]] = []
    for shard in manifest["shards"]:
        if shard["table"] == "papers" and shard["rows"] > 0:
            stem = Path(shard["path"]).stem
            paper_shards.append((stem, int(shard["rows"])))

    def sort_key(item: tuple[str, int]) -> tuple[int, str]:
        stem = item[0]
        if stem.startswith("oa_"):
            return (0, stem)
        if stem.startswith("dblp_"):
            return (1, stem)
        return (2, stem)

    paper_shards.sort(key=sort_key)

    if target_works <= 0:
        return paper_shards, sum(r for _, r in paper_shards)

    selected: list[tuple[str, int]] = []
    running = 0
    needed = int(target_works * 1.02)
    for stem, rows in paper_shards:
        selected.append((stem, rows))
        running += rows
        if running >= needed:
            break
    return selected, running


def dir_size_bytes(path: Path) -> int:
    return sum(p.stat().st_size for p in path.rglob("*") if p.is_file())


def new_con(threads: int, mem_gb: int, temp_dir: Path, max_temp_gb: int) -> duckdb.DuckDBPyConnection:
    con = duckdb.connect(":memory:")
    con.execute(f"PRAGMA threads={max(threads, 1)}")
    con.execute(f"PRAGMA memory_limit='{max(mem_gb, 2)}GB'")
    con.execute(f"PRAGMA temp_directory={sql_quote(str(temp_dir))}")
    con.execute(f"PRAGMA max_temp_directory_size='{max(max_temp_gb, 2)}GiB'")
    con.execute("PRAGMA preserve_insertion_order=false")
    return con


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--input-batch",
        type=Path,
        default=Path(os.environ.get("INPUT_BATCH_DIR", str(Path.home() / "data/batches/scale_v1"))),
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path(os.environ.get("DATA_DIR", str(Path.home() / "data_5m"))),
    )
    parser.add_argument(
        "--target-works",
        type=int,
        default=int(os.environ.get("TARGET_WORKS", "5000000")),
        help="Target paper count (0 = full dataset)",
    )
    parser.add_argument(
        "--threads",
        type=int,
        default=int(os.environ.get("BUILD_THREADS", "4")),
    )
    parser.add_argument(
        "--memory-limit-gb",
        type=int,
        default=int(os.environ.get("DUCKDB_MEMORY_GB", "10")),
    )
    parser.add_argument(
        "--max-temp-gb",
        type=int,
        default=int(os.environ.get("DUCKDB_MAX_TEMP_GB", "12")),
    )
    parser.add_argument("--temp-dir", type=Path, default=None)
    parser.add_argument("--generation", default=None)
    parser.add_argument("--max-authors-per-work", type=int, default=200)
    parser.add_argument("--no-citations", action="store_true")
    parser.add_argument("--no-abstracts", action="store_true")
    args = parser.parse_args()

    t_start = time.monotonic()
    input_batch = args.input_batch.expanduser().resolve()
    out_dir = args.output_dir.expanduser().resolve()
    temp_dir = (
        args.temp_dir.expanduser().resolve()
        if args.temp_dir
        else out_dir.parent / f".duckdb_tmp_{out_dir.name}"
    )
    generation = args.generation or (
        f"l4-{args.target_works // 1_000_000}m-real" if args.target_works > 0 else "full-100m-real"
    )

    selected_shards, approx_rows = select_shard_groups(input_batch, args.target_works)
    print(
        f"[subset] input={input_batch} output={out_dir} target_works={args.target_works} "
        f"selected_shard_groups={len(selected_shards)} approx_raw_papers={approx_rows:,}",
        flush=True,
    )

    if out_dir.exists():
        shutil.rmtree(out_dir)
    for sub in ["works", "authorships", "scholars"] + ([] if args.no_citations else ["citations"]):
        (out_dir / sub).mkdir(parents=True, exist_ok=True)
    if temp_dir.exists():
        shutil.rmtree(temp_dir)
    temp_dir.mkdir(parents=True, exist_ok=True)

    timings: dict[str, float] = {}
    works_count = 0
    authorships_count = 0
    scholars_count = 0
    citations_count: int | None = None
    abstract_expr = "CAST(NULL AS VARCHAR)" if args.no_abstracts else "abstractText"
    used_stems: list[str] = []

    try:
        # ------------------------------------------------------------------
        # Stage 1: Per-shard streaming export of works/ and authorships/
        # Each shard (~120k papers) is completely self-contained -> O(1) RAM!
        # ------------------------------------------------------------------
        t0 = time.monotonic()
        seen_works_file = temp_dir / "seen_works.duckdb"
        seen_con = duckdb.connect(str(seen_works_file))
        seen_con.execute(f"PRAGMA threads={max(args.threads, 1)}")
        seen_con.execute(f"PRAGMA memory_limit='{max(args.memory_limit_gb, 2)}GB'")
        seen_con.execute(f"PRAGMA temp_directory={sql_quote(str(temp_dir))}")
        seen_con.execute(f"PRAGMA max_temp_directory_size='{max(args.max_temp_gb, 2)}GiB'")
        seen_con.execute("CREATE TABLE seen_ids (id VARCHAR PRIMARY KEY)")
        if not args.no_citations:
            seen_con.execute("CREATE TABLE id_map (id_type VARCHAR, id_norm VARCHAR, work_id VARCHAR)")

        shard_idx = 0
        for stem, _ in selected_shards:
            remaining = args.target_works - works_count if args.target_works > 0 else 0
            if args.target_works > 0 and remaining <= 0:
                break

            p_file = input_batch / "papers" / f"{stem}.parquet"
            if not p_file.is_file():
                continue
            s_file = input_batch / "subjects" / f"{stem}.parquet"
            af_file = input_batch / "affiliations" / f"{stem}.parquet"
            l_file = input_batch / "locations" / f"{stem}.parquet"
            au_file = input_batch / "authorships" / f"{stem}.parquet"
            id_file = input_batch / "paper_identifiers" / f"{stem}.parquet"

            limit_sql = f"LIMIT {remaining}" if args.target_works > 0 else ""

            seen_con.execute("DROP TABLE IF EXISTS cur_works")
            seen_con.execute(
                f"""
                CREATE TEMP TABLE cur_works AS
                SELECT
                    sourceCode,
                    sourceRecordId,
                    sourceCode || ':' || sourceRecordId AS id,
                    trim(titleRaw) AS title,
                    {abstract_expr} AS abstract_text,
                    CAST(publicationYear AS INTEGER) AS publication_year
                FROM (
                    SELECT
                        sourceCode, sourceRecordId, titleRaw, abstractText, publicationYear,
                        row_number() OVER (PARTITION BY sourceCode, sourceRecordId) AS rn
                    FROM read_parquet({sql_quote(str(p_file))})
                    WHERE titleRaw IS NOT NULL AND trim(titleRaw) <> ''
                ) p
                WHERE rn = 1
                  AND NOT EXISTS (
                      SELECT 1 FROM seen_ids s WHERE s.id = p.sourceCode || ':' || p.sourceRecordId
                  )
                {limit_sql}
                """
            )
            cur_n = int(seen_con.execute("SELECT count(*) FROM cur_works").fetchone()[0])
            if cur_n == 0:
                continue
            seen_con.execute("INSERT INTO seen_ids SELECT id FROM cur_works")
            used_stems.append(stem)

            # Build per-shard side aggregates (only ~120k works -> <200 MB RAM!)
            if s_file.is_file():
                seen_con.execute(
                    f"""
                    CREATE OR REPLACE TEMP TABLE cur_topics AS
                    SELECT id, list(lbl ORDER BY lbl)[1:10] AS topic_ids
                    FROM (
                        SELECT DISTINCT
                            s.sourceCode || ':' || s.sourceRecordId AS id,
                            trim(s.labelRaw) AS lbl
                        FROM read_parquet({sql_quote(str(s_file))}) s
                        SEMI JOIN cur_works w
                          ON s.sourceCode = w.sourceCode AND s.sourceRecordId = w.sourceRecordId
                        WHERE s.labelRaw IS NOT NULL AND trim(s.labelRaw) <> ''
                    )
                    GROUP BY id
                    """
                )
            else:
                seen_con.execute("CREATE OR REPLACE TEMP TABLE cur_topics (id VARCHAR, topic_ids VARCHAR[])")

            if af_file.is_file():
                seen_con.execute(
                    f"""
                    CREATE OR REPLACE TEMP TABLE cur_orgs AS
                    SELECT id, list(org ORDER BY org)[1:20] AS organizations
                    FROM (
                        SELECT DISTINCT
                            a.sourceCode || ':' || a.sourceRecordId AS id,
                            COALESCE(NULLIF(trim(a.institutionName), ''), NULLIF(trim(a.affiliationRaw), '')) AS org
                        FROM read_parquet({sql_quote(str(af_file))}) a
                        SEMI JOIN cur_works w
                          ON a.sourceCode = w.sourceCode AND a.sourceRecordId = w.sourceRecordId
                        WHERE COALESCE(NULLIF(trim(a.institutionName), ''), NULLIF(trim(a.affiliationRaw), '')) IS NOT NULL
                    )
                    GROUP BY id
                    """
                )
            else:
                seen_con.execute("CREATE OR REPLACE TEMP TABLE cur_orgs (id VARCHAR, organizations VARCHAR[])")

            if l_file.is_file():
                seen_con.execute(
                    f"""
                    CREATE OR REPLACE TEMP TABLE cur_urls AS
                    SELECT id, {compact_url_sql("fullTextUrl")} AS full_text_url_compact
                    FROM (
                        SELECT
                            l.sourceCode || ':' || l.sourceRecordId AS id,
                            trim(l.fullTextUrl) AS fullTextUrl,
                            row_number() OVER (
                                PARTITION BY l.sourceCode, l.sourceRecordId ORDER BY l.locationSlot ASC
                            ) AS rn
                        FROM read_parquet({sql_quote(str(l_file))}) l
                        SEMI JOIN cur_works w
                          ON l.sourceCode = w.sourceCode AND l.sourceRecordId = w.sourceRecordId
                        WHERE l.isOpenAccess IS TRUE
                          AND l.licenseCode IS NOT NULL AND trim(l.licenseCode) <> ''
                          AND l.fullTextUrl IS NOT NULL AND starts_with(trim(l.fullTextUrl), 'https://')
                    )
                    WHERE rn = 1
                    """
                )
            else:
                seen_con.execute("CREATE OR REPLACE TEMP TABLE cur_urls (id VARCHAR, full_text_url_compact VARCHAR)")

            work_out = out_dir / "works" / f"part-{shard_idx:05d}.parquet"
            seen_con.execute(
                f"""
                COPY (
                    SELECT
                        w.id,
                        w.title,
                        w.abstract_text,
                        'PAPER' AS kind,
                        'REAL' AS nature,
                        COALESCE(t.topic_ids, CAST([] AS VARCHAR[])) AS topic_ids,
                        COALESCE(o.organizations, CAST([] AS VARCHAR[])) AS organizations,
                        w.publication_year,
                        u.full_text_url_compact
                    FROM cur_works w
                    LEFT JOIN cur_topics t ON t.id = w.id
                    LEFT JOIN cur_orgs o ON o.id = w.id
                    LEFT JOIN cur_urls u ON u.id = w.id
                ) TO {sql_quote(str(work_out))} (FORMAT PARQUET, COMPRESSION ZSTD)
                """
            )
            works_count += cur_n

            # Per-shard authorships export (excluding hyper-authored works > max_authors_per_work)
            auth_out = out_dir / "authorships" / f"part-{shard_idx:05d}.parquet"
            if au_file.is_file():
                seen_con.execute(
                    f"""
                    CREATE OR REPLACE TEMP TABLE cur_auth AS
                    SELECT DISTINCT
                        a.sourceCode || ':' || a.sourceRecordId AS work_id,
                        COALESCE(
                            'OA:' || NULLIF(trim(a.openAlexAuthorId), ''),
                            'ORCID:' || NULLIF(trim(a.orcid), ''),
                            'DBLP:' || NULLIF(trim(a.dblpPid), ''),
                            'NAME:' || COALESCE(NULLIF(trim(a.authorNameNormalized), ''), NULLIF(trim(a.authorNameRaw), ''))
                        ) AS scholar_id
                    FROM read_parquet({sql_quote(str(au_file))}) a
                    SEMI JOIN cur_works w
                      ON a.sourceCode = w.sourceCode AND a.sourceRecordId = w.sourceRecordId
                    """
                )
                seen_con.execute(
                    f"""
                    CREATE OR REPLACE TEMP TABLE cur_auth_ok AS
                    SELECT a.scholar_id AS "from", a.work_id AS "to"
                    FROM cur_auth a
                    SEMI JOIN (
                        SELECT work_id FROM cur_auth
                        WHERE scholar_id IS NOT NULL
                        GROUP BY work_id
                        HAVING count(*) <= {args.max_authors_per_work}
                    ) q ON a.work_id = q.work_id
                    WHERE a.scholar_id IS NOT NULL
                    """
                )
                cur_auth_n = int(seen_con.execute("SELECT count(*) FROM cur_auth_ok").fetchone()[0])
                seen_con.execute(
                    f"COPY (SELECT \"from\", \"to\" FROM cur_auth_ok) TO {sql_quote(str(auth_out))} (FORMAT PARQUET, COMPRESSION ZSTD)"
                )
                authorships_count += cur_auth_n
            else:
                seen_con.execute(
                    f"COPY (SELECT CAST(NULL AS VARCHAR) AS \"from\", CAST(NULL AS VARCHAR) AS \"to\" WHERE false) "
                    f"TO {sql_quote(str(auth_out))} (FORMAT PARQUET, COMPRESSION ZSTD)"
                )

            # Accumulate lightweight ID lookup for citation semi-join
            if not args.no_citations:
                seen_con.execute(
                    """
                    INSERT INTO id_map
                    SELECT 'OPENALEX_WORK', lower(sourceRecordId), id
                    FROM cur_works WHERE sourceCode = 'OPENALEX'
                    """
                )
                if id_file.is_file():
                    seen_con.execute(
                        f"""
                        INSERT INTO id_map
                        SELECT DISTINCT upper(i.idType), lower(i.idNormalized), i.sourceCode || ':' || i.sourceRecordId
                        FROM read_parquet({sql_quote(str(id_file))}) i
                        SEMI JOIN cur_works w
                          ON i.sourceCode = w.sourceCode AND i.sourceRecordId = w.sourceRecordId
                        WHERE upper(i.idType) = 'DOI'
                          AND i.idNormalized IS NOT NULL AND i.idNormalized <> ''
                        """
                    )

            shard_idx += 1
            if shard_idx % 10 == 0 or (args.target_works > 0 and works_count >= args.target_works):
                print(
                    f"[subset] progress shards={shard_idx}/{len(selected_shards)} "
                    f"works={works_count:,} authorships={authorships_count:,} "
                    f"elapsed={time.monotonic() - t0:.1f}s",
                    flush=True,
                )

        timings["export_works_and_authorships_s"] = round(time.monotonic() - t0, 2)

        # ------------------------------------------------------------------
        # Stage 2: Distinct scholars strictly closed over exported authorships/
        # ------------------------------------------------------------------
        t1 = time.monotonic()
        sch_tmp = out_dir / "scholars" / "_tmp"
        sch_tmp.mkdir(parents=True, exist_ok=True)
        seen_con.execute(
            f"""
            COPY (
                SELECT DISTINCT "from" AS id
                FROM read_parquet({sql_quote(str(out_dir / 'authorships' / 'part-*.parquet'))})
            ) TO {sql_quote(str(sch_tmp))}
            (FORMAT PARQUET, COMPRESSION ZSTD, FILE_SIZE_BYTES '128MB', OVERWRITE_OR_IGNORE true)
            """
        )
        sch_files = sorted(sch_tmp.glob("*.parquet"))
        if not sch_files:
            seen_con.execute(
                f"COPY (SELECT CAST(NULL AS VARCHAR) AS id WHERE false) "
                f"TO {sql_quote(str(out_dir / 'scholars' / 'part-00000.parquet'))} (FORMAT PARQUET, COMPRESSION ZSTD)"
            )
        else:
            for idx, f in enumerate(sch_files):
                f.rename(out_dir / "scholars" / f"part-{idx:05d}.parquet")
        shutil.rmtree(sch_tmp)
        scholars_count = int(
            seen_con.execute(
                f"SELECT count(*) FROM read_parquet({sql_quote(str(out_dir / 'scholars' / 'part-*.parquet'))})"
            ).fetchone()[0]
        )
        timings["export_scholars_s"] = round(time.monotonic() - t1, 2)
        print(f"[subset] exported scholars={scholars_count:,} in {timings['export_scholars_s']}s", flush=True)

        # ------------------------------------------------------------------
        # Stage 3: Per-shard streaming citations/ (strictly closed on both ends!)
        # ------------------------------------------------------------------
        if not args.no_citations:
            t2 = time.monotonic()
            seen_con.execute(
                """
                CREATE TABLE unique_id_map AS
                SELECT id_type, id_norm, min(work_id) AS work_id
                FROM id_map
                GROUP BY id_type, id_norm
                """
            )
            seen_con.execute("DROP TABLE id_map")
            citations_count = 0
            cit_idx = 0
            for stem in used_stems:
                r_file = input_batch / "references" / f"{stem}.parquet"
                if not r_file.is_file():
                    continue
                cit_out = out_dir / "citations" / f"part-{cit_idx:05d}.parquet"
                seen_con.execute(
                    f"""
                    CREATE OR REPLACE TEMP TABLE cur_cites AS
                    SELECT DISTINCT
                        r.sourceCode || ':' || r.sourceRecordId AS "from",
                        m.work_id AS "to"
                    FROM read_parquet({sql_quote(str(r_file))}) r
                    SEMI JOIN seen_ids w
                      ON w.id = r.sourceCode || ':' || r.sourceRecordId
                    JOIN unique_id_map m
                      ON upper(r.targetIdType) = m.id_type
                     AND lower(r.targetIdNormalized) = m.id_norm
                    WHERE r.targetIdNormalized IS NOT NULL
                      AND r.sourceCode || ':' || r.sourceRecordId <> m.work_id
                    """
                )
                c_n = int(seen_con.execute("SELECT count(*) FROM cur_cites").fetchone()[0])
                if c_n > 0:
                    seen_con.execute(
                        f'COPY (SELECT "from", "to" FROM cur_cites) TO {sql_quote(str(cit_out))} (FORMAT PARQUET, COMPRESSION ZSTD)'
                    )
                    citations_count += c_n
                    cit_idx += 1
            if cit_idx == 0:
                seen_con.execute(
                    f'COPY (SELECT CAST(NULL AS VARCHAR) AS "from", CAST(NULL AS VARCHAR) AS "to" WHERE false) '
                    f"TO {sql_quote(str(out_dir / 'citations' / 'part-00000.parquet'))} (FORMAT PARQUET, COMPRESSION ZSTD)"
                )
            timings["export_citations_s"] = round(time.monotonic() - t2, 2)
            print(f"[subset] exported citations={citations_count:,} in {timings['export_citations_s']}s", flush=True)

        seen_con.close()
    finally:
        if temp_dir.exists():
            shutil.rmtree(temp_dir, ignore_errors=True)

    lines = [
        f"generation={generation}",
        "revision=1",
        f"works={works_count}",
        f"scholars={scholars_count}",
        f"authorships={authorships_count}",
        "scope_columns=true",
        "year_column=true",
        "full_text_column=true",
    ]
    if citations_count is not None:
        lines.append(f"citations={citations_count}")
    (out_dir / "manifest.properties").write_text("\n".join(lines) + "\n", encoding="utf-8")

    sizes = {
        table: dir_size_bytes(out_dir / table)
        for table in ["works", "scholars", "authorships", "citations"]
        if (out_dir / table).is_dir()
    }
    stats = {
        "createdAt": datetime.now(timezone.utc).isoformat(),
        "inputBatch": str(input_batch),
        "outputDir": str(out_dir),
        "generation": generation,
        "selectedShardGroups": len(used_stems),
        "counts": {
            "works": works_count,
            "scholars": scholars_count,
            "authorships": authorships_count,
            "citations": citations_count,
        },
        "sizeBytesByTable": sizes,
        "totalSizeBytes": sum(sizes.values()),
        "totalSizeGB": round(sum(sizes.values()) / (1024 ** 3), 4),
        "timingsSeconds": timings,
        "elapsedTotalSeconds": round(time.monotonic() - t_start, 2),
    }
    (out_dir / "subset_stats.json").write_text(
        json.dumps(stats, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )
    print(json.dumps(stats, ensure_ascii=False), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
