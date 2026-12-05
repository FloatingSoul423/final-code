"""Stream one published query_db snapshot to Zstd Parquet for a Kùzu rebuild."""

import argparse
import json
from pathlib import Path
from uuid import uuid4

import psycopg
from psycopg import IsolationLevel
import pyarrow as pa
from pyarrow import parquet


PUBLIC_WORKS = """
    SELECT a.achievement_id, a.title, a.abstract_text, a.type, a.data_nature,
           ARRAY(SELECT t.topic_id FROM qry_achievement_topic t
                 WHERE t.generation = a.generation AND t.achievement_id = a.achievement_id
                 ORDER BY t.topic_id),
           ARRAY(SELECT DISTINCT o.organization FROM qry_contribution_org o
                 WHERE o.generation = a.generation AND o.achievement_id = a.achievement_id
                 ORDER BY o.organization), a.publication_year::integer
    FROM qry_achievement a
    WHERE a.generation = %s AND a.visibility = 'PUBLIC' AND a.effective_status = 'EFFECTIVE'
"""
QUALIFIED_AUTHORS = """
    FROM qry_contribution c
    JOIN qry_achievement a USING (generation, achievement_id)
    WHERE a.generation = %s AND a.visibility = 'PUBLIC' AND a.effective_status = 'EFFECTIVE'
      AND a.type = 'PAPER' AND c.role = 'AUTHOR'
      AND c.relation_state IN ('AUTO', 'SELF_CONFIRMED')
"""
VECTOR_CANDIDATES = """
    SELECT a.achievement_id, a.title, a.abstract_text
    FROM qry_achievement a
    WHERE a.generation = %s AND a.visibility = 'PUBLIC' AND a.effective_status = 'EFFECTIVE'
      AND a.type = 'PAPER' AND a.data_nature = 'REAL' AND a.citation_source = %s AND a.citation_count > 0
    ORDER BY a.citation_count DESC, a.achievement_id LIMIT %s
"""
TABLES = (
    ("works", ("id", "title", "abstract_text", "kind", "nature", "topic_ids", "organizations", "publication_year"), PUBLIC_WORKS),
    ("scholars", ("id",), "SELECT DISTINCT c.scholar_id " + QUALIFIED_AUTHORS),
    ("authorships", ("from", "to"), "SELECT c.scholar_id, a.achievement_id " + QUALIFIED_AUTHORS),
)


RESOLVED_CITATIONS = """
    SELECT DISTINCT r.citing_achievement_id, r.cited_achievement_id
    FROM core_citation_reference r
    JOIN core_achievement src ON src.id = r.citing_achievement_id
    JOIN core_achievement dst ON dst.id = r.cited_achievement_id
    WHERE r.resolution = 'RESOLVED'
      AND r.citing_achievement_id <> r.cited_achievement_id
      AND src.visibility = 'PUBLIC' AND src.effective_status = 'EFFECTIVE'
      AND dst.visibility = 'PUBLIC' AND dst.effective_status = 'EFFECTIVE'
"""


def write_shards(cursor, directory: Path, columns: tuple[str, ...], shard_rows: int) -> int:
    directory.mkdir()
    types = {"topic_ids": pa.list_(pa.string()), "organizations": pa.list_(pa.string()),
             "publication_year": pa.int32()}
    schema = pa.schema([(column, types.get(column, pa.string())) for column in columns])
    count = 0
    batch_size = min(8192, shard_rows)
    rows = cursor.fetchmany(batch_size)
    # An empty table still needs a typed file for COPY.
    while rows or count == 0:
        with parquet.ParquetWriter(
            directory / f"part-{count // shard_rows:05d}.parquet", schema, compression="zstd"
        ) as output:
            remaining = shard_rows
            while rows and remaining > 0:
                output.write_table(
                    pa.Table.from_arrays(
                        [pa.array(values, type=field.type) for field, values in zip(schema, zip(*rows))],
                        schema=schema,
                    )
                )
                count += len(rows)
                remaining -= len(rows)
                rows = cursor.fetchmany(min(batch_size, remaining or shard_rows))
        if not rows:
            break
    return count


def export(
    root: Path,
    consumer: str,
    shard_rows: int,
    vector_candidates: int,
    citation_source: str,
    core_dsn: str | None = None,
) -> Path:
    identity = str(uuid4())
    staging = root / (identity + ".building")
    staging.mkdir()
    with psycopg.connect("") as connection:
        connection.isolation_level = IsolationLevel.REPEATABLE_READ
        connection.read_only = True
        row = connection.execute(
            """
            SELECT s.active_generation, s.published_revision
            FROM qry_consumer_state s
            JOIN qry_generation g ON g.generation = s.active_generation
            WHERE s.consumer_id = %s AND g.status = 'READY'
            """,
            (consumer,),
        ).fetchone()
        if row is None:
            raise RuntimeError("Query consumer has no ready published generation")
        generation, revision = row
        if not generation or any(value in generation for value in "\r\n\\"):
            raise RuntimeError("Invalid published generation")

        lines = [f"generation={generation}", f"revision={revision}", "scope_columns=true", "year_column=true"]
        for table, columns, statement in TABLES:
            with connection.cursor(name=table) as cursor:
                cursor.execute(statement, (generation,))
                count = write_shards(cursor, staging / table, columns, shard_rows)
                lines.append(f"{table}={count}")
        if vector_candidates:
            with connection.cursor(name="vector_candidates") as cursor:
                cursor.execute(VECTOR_CANDIDATES, (generation, citation_source, vector_candidates))
                count = write_shards(cursor, staging / "vector-candidates", ("id", "title", "abstract_text"), shard_rows)
            (staging / "vector-candidates" / "manifest.json").write_text(json.dumps({
                "generation": generation, "publishedRevision": revision, "citationSource": citation_source,
                "targetCount": vector_candidates, "candidateCount": count,
            }) + "\n", encoding="utf-8")
        if core_dsn:
            exported_ids = set()
            for shard in sorted((staging / "works").glob("part-*.parquet")):
                exported_ids.update(parquet.read_table(shard, columns=["id"])["id"].to_pylist())
            with psycopg.connect(core_dsn) as core_conn:
                core_conn.isolation_level = IsolationLevel.REPEATABLE_READ
                core_conn.read_only = True
                with core_conn.cursor(name="resolved_citations") as cursor:
                    cursor.execute(RESOLVED_CITATIONS)
                    filtered = [
                        (src, dst)
                        for src, dst in cursor
                        if src in exported_ids and dst in exported_ids
                    ]
            cit_dir = staging / "citations"
            cit_dir.mkdir()
            schema = pa.schema([("from", pa.string()), ("to", pa.string())])
            if not filtered:
                parquet.write_table(
                    pa.Table.from_arrays([pa.array([], pa.string()), pa.array([], pa.string())], schema=schema),
                    cit_dir / "part-00000.parquet",
                    compression="zstd",
                )
            else:
                for offset in range(0, len(filtered), shard_rows):
                    chunk = filtered[offset : offset + shard_rows]
                    parquet.write_table(
                        pa.Table.from_arrays(
                            [pa.array([r[0] for r in chunk], pa.string()), pa.array([r[1] for r in chunk], pa.string())],
                            schema=schema,
                        ),
                        cit_dir / f"part-{offset // shard_rows:05d}.parquet",
                        compression="zstd",
                    )
            lines.append(f"citations={len(filtered)}")

    (staging / "manifest.properties").write_text("\n".join(lines) + "\n", encoding="utf-8")
    destination = root / identity
    staging.rename(destination)
    return destination


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output_root", type=Path)
    parser.add_argument("--consumer", default="query")
    parser.add_argument("--shard-rows", type=int, default=10_000_000)
    parser.add_argument("--vector-candidates", type=int, default=0,
                        help="Export up to this many highly cited papers for later embedding")
    parser.add_argument("--citation-source", default="OPENALEX")
    parser.add_argument("--core-dsn", default=None,
                        help="Optional read-only core_db DSN to export resolved public citation edges")
    args = parser.parse_args()
    if args.shard_rows < 1:
        parser.error("--shard-rows must be positive")
    if not 0 <= args.vector_candidates <= 2_000_000 or not args.citation_source.strip():
        parser.error("Candidate limit must be between 0 and 2,000,000 and citation source must be nonempty")
    args.output_root.mkdir(parents=True, exist_ok=True)
    print(export(args.output_root, args.consumer, args.shard_rows, args.vector_candidates, args.citation_source, args.core_dsn))


if __name__ == "__main__":
    main()
