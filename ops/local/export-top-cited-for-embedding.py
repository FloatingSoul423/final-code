"""Export top-N highest-cited REAL papers from a scale_v1 batch for offline embedding generation.

Reads the compact citation_observations/ table (~0.8 GB for 100M papers) to rank papers by
citedByCount DESC, then joins once against papers/ to emit a slim Zstd Parquet dataset
(id, title, abstract_text, cited_by_count, publication_year) suitable for MLU370/GPU/CPU encoding.

Supports exporting:
  - global Top-N across the entire 100M scale_v1 batch (--global-top 2000000)
  - optional guaranteed Top-M strictly inside an existing Kuzu subset such as ~/data_5m/works
    (--subset-works-dir ~/data_5m/works --subset-top 500000)
so a single offline MLU370 encoding pass produces vectors usable for both Ortus 5M and Huawei 100M.
"""

import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import shutil
import time

import duckdb


def sql_quote(text: str) -> str:
    return "'" + text.replace("'", "''") + "'"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--input-batch",
        type=Path,
        default=Path.home() / "data/batches/scale_v1",
        help="Path to scale_v1 batch directory containing papers/ and citation_observations/",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path.home() / "data_top2m_candidates",
        help="Output directory for vector-candidates Parquet shards and manifest.json",
    )
    parser.add_argument(
        "--global-top",
        type=int,
        default=2_000_000,
        help="Top-N highest-cited papers from the full batch (0 to disable)",
    )
    parser.add_argument(
        "--subset-works-dir",
        type=Path,
        default=None,
        help="Optional existing works/ Parquet dir (e.g. ~/data_5m/works) to also include Top-M from",
    )
    parser.add_argument(
        "--subset-top",
        type=int,
        default=500_000,
        help="Top-M highest-cited papers guaranteed inside --subset-works-dir",
    )
    parser.add_argument("--threads", type=int, default=4)
    parser.add_argument("--memory-limit-gb", type=int, default=10)
    parser.add_argument("--max-temp-gb", type=int, default=12)
    parser.add_argument("--shard-size-mb", type=int, default=128)
    args = parser.parse_args()

    if args.global_top <= 0 and (args.subset_works_dir is None or args.subset_top <= 0):
        raise SystemExit("Specify --global-top > 0 and/or --subset-works-dir with --subset-top > 0")

    t0 = time.monotonic()
    batch = args.input_batch.expanduser().resolve()
    out_dir = args.output_dir.expanduser().resolve()
    tmp_dir = out_dir.parent / f".duckdb_tmp_{out_dir.name}"
    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    if tmp_dir.exists():
        shutil.rmtree(tmp_dir)
    tmp_dir.mkdir(parents=True, exist_ok=True)

    cit_glob = str(batch / "citation_observations" / "*.parquet")
    papers_glob = str(batch / "papers" / "*.parquet")

    try:
        con = duckdb.connect(str(tmp_dir / "rank.duckdb"))
        con.execute(f"PRAGMA threads={max(args.threads, 1)}")
        con.execute(f"PRAGMA memory_limit='{max(args.memory_limit_gb, 2)}GB'")
        con.execute(f"PRAGMA temp_directory={sql_quote(str(tmp_dir))}")
        con.execute(f"PRAGMA max_temp_directory_size='{max(args.max_temp_gb, 2)}GiB'")
        con.execute("PRAGMA preserve_insertion_order=false")

        con.execute(
            "CREATE TABLE selected_keys ("
            "sourceCode VARCHAR, sourceRecordId VARCHAR, id VARCHAR, cited_by_count INTEGER)"
        )

        if args.global_top > 0:
            t_rank = time.monotonic()
            # Fast pre-filter (top 2% of 100M papers typically have citedByCount >= 20);
            # automatically relaxes to > 0 if fewer than global_top rows qualify.
            min_thresh = 20
            qual_n = int(
                con.execute(
                    f"SELECT count(*) FROM read_parquet({sql_quote(cit_glob)}) "
                    f"WHERE citedByCount >= {min_thresh}"
                ).fetchone()[0]
            )
            eff_thresh = min_thresh if qual_n >= int(args.global_top * 1.05) else 1
            print(
                f"[top-cited] global pre-filter threshold>={eff_thresh} (rows>={min_thresh}: {qual_n:,})",
                flush=True,
            )
            con.execute(
                f"""
                INSERT INTO selected_keys
                SELECT
                    sourceCode,
                    sourceRecordId,
                    sourceCode || ':' || sourceRecordId AS id,
                    cited_by_count
                FROM (
                    SELECT
                        sourceCode,
                        sourceRecordId,
                        max(citedByCount) AS cited_by_count
                    FROM read_parquet({sql_quote(cit_glob)})
                    WHERE citedByCount IS NOT NULL AND citedByCount >= {eff_thresh}
                    GROUP BY sourceCode, sourceRecordId
                )
                ORDER BY cited_by_count DESC, id ASC
                LIMIT {args.global_top}
                """
            )
            g_n = int(con.execute("SELECT count(*) FROM selected_keys").fetchone()[0])
            print(
                f"[top-cited] global top selected={g_n:,} in {time.monotonic() - t_rank:.1f}s",
                flush=True,
            )

        subset_added = 0
        if args.subset_works_dir is not None and args.subset_top > 0:
            t_sub = time.monotonic()
            sub_glob = str(args.subset_works_dir.expanduser().resolve() / "part-*.parquet")
            con.execute(
                f"""
                CREATE TEMP TABLE subset_ids AS
                SELECT id FROM read_parquet({sql_quote(sub_glob)})
                """
            )
            con.execute(
                f"""
                INSERT INTO selected_keys
                SELECT
                    c.sourceCode,
                    c.sourceRecordId,
                    c.sourceCode || ':' || c.sourceRecordId AS id,
                    max(c.citedByCount) AS cited_by_count
                FROM read_parquet({sql_quote(cit_glob)}) c
                SEMI JOIN subset_ids s
                  ON s.id = c.sourceCode || ':' || c.sourceRecordId
                WHERE c.citedByCount IS NOT NULL AND c.citedByCount > 0
                GROUP BY c.sourceCode, c.sourceRecordId
                ORDER BY cited_by_count DESC, id ASC
                LIMIT {args.subset_top}
                """
            )
            subset_added = int(con.execute("SELECT count(*) FROM selected_keys").fetchone()[0])
            print(
                f"[top-cited] after union with subset top={args.subset_top:,} "
                f"raw_selected={subset_added:,} in {time.monotonic() - t_sub:.1f}s",
                flush=True,
            )

        con.execute(
            """
            CREATE TABLE target_keys AS
            SELECT
                sourceCode,
                sourceRecordId,
                id,
                max(cited_by_count) AS cited_by_count
            FROM selected_keys
            GROUP BY sourceCode, sourceRecordId, id
            """
        )
        con.execute("DROP TABLE selected_keys")
        target_n = int(con.execute("SELECT count(*) FROM target_keys").fetchone()[0])
        min_cit, max_cit = con.execute(
            "SELECT min(cited_by_count), max(cited_by_count) FROM target_keys"
        ).fetchone()
        print(
            f"[top-cited] deduplicated targets={target_n:,} citedByCount=[{min_cit}..{max_cit}]",
            flush=True,
        )

        t_join = time.monotonic()
        tmp_parts = out_dir / "_parts"
        tmp_parts.mkdir(parents=True, exist_ok=True)
        con.execute(
            f"""
            COPY (
                SELECT id, title, abstract_text, cited_by_count, publication_year
                FROM (
                    SELECT
                        t.id,
                        trim(p.titleRaw) AS title,
                        p.abstractText AS abstract_text,
                        t.cited_by_count,
                        CAST(p.publicationYear AS INTEGER) AS publication_year,
                        row_number() OVER (PARTITION BY t.id) AS rn
                    FROM read_parquet({sql_quote(papers_glob)}) p
                    JOIN target_keys t
                      ON p.sourceCode = t.sourceCode AND p.sourceRecordId = t.sourceRecordId
                    WHERE p.titleRaw IS NOT NULL AND trim(p.titleRaw) <> ''
                )
                WHERE rn = 1
                ORDER BY cited_by_count DESC, id ASC
            ) TO {sql_quote(str(tmp_parts))}
            (FORMAT PARQUET, COMPRESSION ZSTD, FILE_SIZE_BYTES '{args.shard_size_mb}MB', OVERWRITE_OR_IGNORE true)
            """
        )
        parts = sorted(tmp_parts.glob("*.parquet"))
        for idx, p in enumerate(parts):
            p.rename(out_dir / f"part-{idx:05d}.parquet")
        shutil.rmtree(tmp_parts)

        exported_n, with_abs_n = con.execute(
            f"""
            SELECT count(*), count(abstract_text)
            FROM read_parquet({sql_quote(str(out_dir / 'part-*.parquet'))})
            """
        ).fetchone()
        con.close()
    finally:
        if tmp_dir.exists():
            shutil.rmtree(tmp_dir, ignore_errors=True)

    total_bytes = sum(p.stat().st_size for p in out_dir.glob("part-*.parquet"))
    meta = {
        "createdAt": datetime.now(timezone.utc).isoformat(),
        "inputBatch": str(batch),
        "subsetWorksDir": str(args.subset_works_dir) if args.subset_works_dir else None,
        "globalTop": args.global_top,
        "subsetTop": args.subset_top if args.subset_works_dir else 0,
        "exportedRows": int(exported_n),
        "rowsWithAbstract": int(with_abs_n),
        "citedByCountMin": int(min_cit) if min_cit is not None else 0,
        "citedByCountMax": int(max_cit) if max_cit is not None else 0,
        "shards": len(parts),
        "totalSizeBytes": total_bytes,
        "totalSizeMB": round(total_bytes / (1024 ** 2), 2),
        "elapsedSeconds": round(time.monotonic() - t0, 2),
    }
    (out_dir / "manifest.json").write_text(
        json.dumps(meta, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )
    print(json.dumps(meta, indent=2, ensure_ascii=False), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
