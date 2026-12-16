"""Run the PG and Kùzu load drivers against fresh, loopback-only local services."""

import argparse
from contextlib import ExitStack, contextmanager
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import secrets
import subprocess
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, build_opener
from uuid import UUID

import psycopg
from redis import Redis


REPO = Path(__file__).resolve().parents[2]
SCRIPTS = REPO / "tests" / "perf"
PG_IMAGE = "postgres:16-alpine"
REDIS_IMAGE = "redis:7.2.3"
KUZU_BUFFER_MIB = 512
KUZU_SEARCH_SLOTS = 8
PROCESS_ARGS = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}


def run(*args, timeout=240, **kwargs):
    return subprocess.run(
        [str(arg) for arg in args], cwd=REPO, timeout=timeout, **PROCESS_ARGS, **kwargs,
    )


def capture(*args, env=None):
    return run(*args, stdout=subprocess.PIPE, text=True, encoding="utf-8", env=env, check=True).stdout.strip()


def wait_for(probe, description):
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        try:
            result = probe()
            if result:
                return result
        except (HTTPError, URLError, psycopg.OperationalError):
            pass
        time.sleep(0.25)
    raise RuntimeError(f"Timed out waiting for {description}")


@contextmanager
def container(image, service_port, *options, env=None):
    container_id = capture("docker", "run", "-d", "--rm", "--publish", f"127.0.0.1::{service_port}", *options, image, env=env)
    if not re.fullmatch(r"[0-9a-f]{64}", container_id):
        raise RuntimeError(f"Unexpected Docker container identifier for {image}")
    try:
        mapping = capture("docker", "port", container_id, f"{service_port}/tcp")
        yield container_id, int(mapping.removeprefix("127.0.0.1:"))
    finally:
        run("docker", "stop", container_id, stdout=subprocess.DEVNULL, check=True)


@contextmanager
def java_service(jar, dsn, log_path, env, *options):
    log = log_path.open("wb")
    try:
        process = subprocess.Popen(
            ["java", "-XX:ActiveProcessorCount=4", "-Xmx768m", "-jar", str(jar),
             "--server.address=127.0.0.1", "--server.port=0",
             f"--spring.datasource.url={dsn}", "--spring.datasource.username=cn_perf",
             f"--spring.flyway.url={dsn}", "--spring.flyway.user=cn_perf",
             "--logging.charset.console=UTF-8", "--management.health.redis.enabled=false", *options],
            env=env, cwd=log_path.parent, stdout=log, stderr=subprocess.STDOUT, **PROCESS_ARGS,
        )
        try:
            def port_in_log():
                if process.poll() is not None:
                    raise RuntimeError(f"{jar.name} exited, see {log_path}")
                match = re.search(r"Tomcat started on port (\d+)", log_path.read_text(encoding="utf-8", errors="replace"))
                return f"http://127.0.0.1:{match[1]}" if match else None

            yield wait_for(port_in_log, jar.name), process.pid
        finally:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)
    finally:
        log.close()


def peak_rss_bytes(pid):
    if os.name == "nt":
        return int(capture("powershell.exe", "-NoProfile", "-Command", f"(Get-Process -Id {pid}).PeakWorkingSet64"))
    status = Path(f"/proc/{pid}/status")
    match = re.search(r"^VmHWM:\s+(\d+) kB", status.read_text(), re.MULTILINE) if status.exists() else None
    return int(match[1]) * 1024 if match else None


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def query_db(pg, db, statement):
    with psycopg.connect(**pg, dbname=db) as connection:
        result = connection.execute(statement)
        return result.fetchall() if result.description else None


def seed(container_id, db, rows, source):
    with source.open("rb") as sql:
        run("docker", "exec", "-i", container_id, "psql", "-Xq", "-U", "cn_perf", "-d", db,
            "-v", f"n={rows}", "-v", "seed=0.42", "-1", stdin=sql, stdout=subprocess.DEVNULL, check=True)


def load_cases(pg):
    details = query_db(pg, "core_perf", """
        SELECT id FROM core_achievement
        WHERE visibility='PUBLIC' AND effective_status='EFFECTIVE' ORDER BY md5(id) LIMIT 200
    """)
    paths = query_db(pg, "query_perf", """
        SELECT e.scholar_a, e.scholar_b FROM qry_coauthor_edge e
        JOIN qry_achievement a USING (generation, achievement_id)
        WHERE a.visibility='PUBLIC' AND a.effective_status='EFFECTIVE'
        ORDER BY md5(e.achievement_id), e.scholar_a, e.scholar_b LIMIT 20
    """)
    works = query_db(pg, "query_perf", """
        SELECT achievement_id FROM qry_achievement
        WHERE visibility='PUBLIC' AND effective_status='EFFECTIVE' ORDER BY md5(achievement_id) LIMIT 40
    """)
    cases = [
        *[dict(kind="search", q=term, minItems=1) for term in ("preflight", "rehearsal")] * 20,
        *[dict(kind="work", id=work_id) for work_id, in works],
        *[dict(kind="work", id=f"perf-absent-{i}", expectedStatus=404) for i in range(10)],
        *[dict(kind="path", **{"from": start, "to": end}, reachable=True) for start, end in paths],
    ]
    assert paths and works and details
    return ([dict(case, dataNature="SIMULATED") for case in cases],
            {"detailIds": [row[0] for row in details], "scholarIds": [row[0] for row in paths]})


def rehearse(args):
    root = args.out.resolve()
    root.mkdir(parents=True)
    started = datetime.now(timezone.utc).isoformat()
    password = secrets.token_hex(16)
    token = secrets.token_urlsafe(24)
    env = {k: v for k, v in os.environ.items() if not k.startswith(("CN_", "SPRING_", "PG", "K6_"))}
    env.update(SPRING_DATASOURCE_PASSWORD=password, SPRING_FLYWAY_PASSWORD=password,
               CN_BOOTSTRAP_ADMIN_PASSWORD="Perf5!" + secrets.token_hex(10),
               CN_QUERY_SERVICE_TOKEN=token, CN_QUERY_INBOUND_CORE_TOKEN=token,
               SMTP_ENABLED="false", K6_NO_USAGE_REPORT="true", NO_PROXY="127.0.0.1,localhost")
    opener = build_opener(ProxyHandler({}))

    def get(base, path):
        with opener.open(base + path, timeout=10) as response:
            return response.read().decode("utf-8")

    with ExitStack() as scope:
        pg_id, pg_port = scope.enter_context(container(
            PG_IMAGE, 5432, "-e", "POSTGRES_USER=cn_perf", "-e", "POSTGRES_PASSWORD",
            "-e", "POSTGRES_INITDB_ARGS=--locale=C --encoding=UTF8",
            env=dict(os.environ, POSTGRES_PASSWORD=password),
        ))
        redis_id, redis_port = scope.enter_context(container(REDIS_IMAGE, 6379))
        redis = scope.enter_context(Redis(host="127.0.0.1", port=redis_port, socket_timeout=3))
        pg = dict(host="127.0.0.1", port=pg_port, user="cn_perf", password=password, connect_timeout=2)

        def create_databases():
            with psycopg.connect(**pg, dbname="postgres", autocommit=True) as connection:
                connection.execute("CREATE DATABASE core_perf")
                connection.execute("CREATE DATABASE query_perf")
                return True

        wait_for(create_databases, "PostgreSQL")
        dsn = f"jdbc:postgresql://127.0.0.1:{pg_port}"
        core, core_pid = scope.enter_context(java_service(
            args.core_jar, dsn + "/core_perf", root / "core.log", env,
            "--cn.outbox.dispatcher-enabled=false", "--spring.session.store-type=none",
            f"--cn.outbox.public-barrier-single-writer={str(args.single_writer).lower()}",
        ))
        snapshots = root / "snapshots"
        query_options = (
            "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.neo4j.Neo4jAutoConfiguration",
            f"--cn.core.base-url={core}", "--cn.projection.worker-enabled=false",
            "--management.endpoints.web.exposure.include=health,prometheus",
            f"--spring.data.redis.port={redis_port}", "--spring.data.redis.password=",
        )
        pg_service = scope.enter_context(ExitStack())
        pg_query, pg_pid = pg_service.enter_context(java_service(
            args.query_jar, dsn + "/query_perf", root / "query-pg.log", env, *query_options,
            "--cn.query.kuzu.enabled=false", "--cn.query.graph.query.mode=POSTGRES_ONLY",
        ))
        print(f"Seeding {args.rows} SIMULATED works", flush=True)
        seed(pg_id, "core_perf", args.rows, SCRIPTS / "seed-core.sql")
        seed(pg_id, "query_perf", args.rows, SCRIPTS / "seed-query.sql")
        query_db(pg, "core_perf", """
            UPDATE core_achievement SET title = title || ' preflight rehearsal',
                title_norm = title_norm || ' preflight rehearsal'
            WHERE right(id, 2) IN ('00', '03');
            UPDATE evt_revision_counter SET current_revision=1, required_public_revision=1;
        """)
        query_db(pg, "query_perf", """
            UPDATE qry_achievement SET title = title || ' preflight rehearsal',
                title_norm = title_norm || ' preflight rehearsal'
            WHERE right(achievement_id, 2) IN ('00', '03');
            UPDATE qry_consumer_state SET published_revision=1, received_revision=1, highest_seen_revision=1;
        """)
        counts, = query_db(pg, "core_perf", """
            SELECT count(*), count(*) FILTER (WHERE visibility='PUBLIC' AND effective_status='EFFECTIVE'),
                (SELECT count(*) FROM raw_source_record),
                md5(string_agg(ROW(id,type,title,
                    CASE WHEN visibility='HIDDEN' THEN 'PRIVATE' ELSE visibility END,
                    effective_status,publication_year)::text, '|' ORDER BY id))
            FROM core_achievement WHERE data_nature='SIMULATED'
        """)
        projected, = query_db(pg, "query_perf", """
            SELECT count(*), count(*) FILTER (WHERE visibility='PUBLIC' AND effective_status='EFFECTIVE'),
                md5(string_agg(ROW(achievement_id,type,title,visibility,effective_status,publication_year)::text,
                    '|' ORDER BY achievement_id)), count(DISTINCT title)
            FROM qry_achievement WHERE generation='gen0001' AND data_nature='SIMULATED'
        """)
        assert counts[:2] == projected[:2] and projected[0] == args.rows and counts[3] == projected[2]
        cases, pg_cases = load_cases(pg)
        write_json(root / "kuzu-cases.json", cases)
        write_json(root / "pg-cases.json", pg_cases)
        print(f"Running PostgreSQL driver at {args.vus} VU", flush=True)
        (root / "prometheus-pg-before.txt").write_text(get(pg_query, "/actuator/prometheus"), encoding="utf-8")
        pg_run = run("node", SCRIPTS / "load.mjs", f"--query={pg_query}", f"--core={core}",
                     f"--vus={args.vus}", f"--warmup={args.warmup}", f"--seconds={args.seconds}",
                     "--think=1000", f"--fixtures={root / 'pg-cases.json'}", f"--out={root / 'pg-load.json'}",
                     env=env, timeout=args.warmup + args.seconds + 60)
        pg_metrics = get(pg_query, "/actuator/prometheus")
        (root / "prometheus-pg-after.txt").write_text(pg_metrics, encoding="utf-8")
        if not pg_run.returncode:
            assert 'uri="/api/v1/public/search/achievements"' in pg_metrics
        pg_peak_rss = peak_rss_bytes(pg_pid)
        pg_service.close()

        exports = root / "parquet"
        exports.mkdir()
        pg_env = dict(env, PGHOST="127.0.0.1", PGPORT=str(pg_port), PGUSER="cn_perf",
                      PGPASSWORD=password, PGDATABASE="query_perf")
        snapshot_started = time.monotonic()
        exported = Path(capture(sys.executable, REPO / "ops/local/export-kuzu-projection.py", exports,
                                "--shard-rows", 25000, env=pg_env))
        export_seconds = time.monotonic() - snapshot_started
        manifest = dict(line.split("=", 1) for line in (exported / "manifest.properties").read_text().splitlines())
        assert int(manifest["works"]) == projected[1] and manifest["revision"] == "1"
        builder = ("java", "-XX:ActiveProcessorCount=4", "-Xmx768m",
                   "-Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder",
                   "-cp", args.query_jar, "org.springframework.boot.loader.launch.PropertiesLauncher")
        print(f"Building native Kùzu snapshot with {manifest['works']} public works", flush=True)
        snapshot_started = time.monotonic()
        snapshot = str(UUID(capture(*builder, "build", snapshots, exported, KUZU_BUFFER_MIB, 4, env=env).splitlines()[-1]))
        build_seconds = time.monotonic() - snapshot_started
        bitmap = root / "work-ids.bloom"
        bloom_key = capture(sys.executable, REPO / "ops/local/build-kuzu-id-bloom.py", exported, snapshot, bitmap, env=env)
        bloom = bitmap.read_bytes()
        redis.set(bloom_key, bloom)
        assert bloom_key == f"cn:query:kuzu:bloom:v1:{snapshot}:1" and redis.get(bloom_key) == bloom
        capture(*builder, "publish", snapshots, snapshot, KUZU_BUFFER_MIB, env=env)
        query, query_pid = scope.enter_context(java_service(
            args.query_jar, dsn + "/query_perf", root / "query-kuzu.log", env, *query_options,
            "--cn.query.kuzu.enabled=true", "--cn.query.kuzu.public-search-enabled=true",
            "--cn.query.kuzu.id-bloom-enabled=true", "--cn.query.kuzu.lucene-enabled=false",
            f"--cn.query.kuzu.buffer-mib={KUZU_BUFFER_MIB}", f"--cn.query.kuzu.snapshot-root={snapshots}",
            f"--cn.query.kuzu.max-concurrent-searches={KUZU_SEARCH_SLOTS}",
            "--cn.query.kuzu.reload-interval-ms=1000", "--cn.query.graph.query.mode=KUZU_STRICT",
        ))
        indexed = "/api/v1/public/search/indexed-achievements"
        probe = wait_for(lambda: json.loads(get(query, indexed + "?q=preflight&dataNature=SIMULATED"))["data"],
                         "published Kùzu snapshot")
        assert probe["publishedRevision"] == 1 and probe["items"]
        (root / "prometheus-kuzu-before.txt").write_text(get(query, "/actuator/prometheus"), encoding="utf-8")
        print(f"Running Kùzu driver at {args.vus} VU", flush=True)
        k6_run = run(args.k6, "run", "--quiet", "--summary-export", root / "k6-load.json", SCRIPTS / "load-kuzu.js",
                     env=dict(env, CN_TEST_QUERY_URL=query, CN_TEST_CASES=str(root / "kuzu-cases.json"),
                              CN_TEST_VUS=str(args.vus), CN_TEST_RAMP=f"{args.warmup}s",
                              CN_TEST_DURATION=f"{args.seconds}s", CN_TEST_THINK_MS="1000",
                              CN_TEST_P95_MS=str(args.kuzu_p95_ms)), timeout=args.warmup + args.seconds + 60)
        metrics = get(query, "/actuator/prometheus")
        (root / "prometheus-kuzu-after.txt").write_text(metrics, encoding="utf-8")
        assert "cn_kuzu_search_duration_seconds_count" in metrics and "http_server_requests_seconds_count" in metrics
        redis_bit_checks = redis.info("commandstats").get("cmdstat_getbit", {}).get("calls", 0)
        if k6_run.returncode in (0, 99):
            assert redis_bit_checks > 0, "No Redis Bloom bit probes were observed"
        write_json(root / "rehearsal.json", {
            "startedAt": started, "host": platform.platform(), "logicalCpuCount": os.cpu_count(),
            "dockerResources": capture("docker", "info", "--format", "{{.NCPU}} CPUs, {{.MemTotal}} bytes"),
            "toolVersions": {"node": capture("node", "--version"), "k6": capture(args.k6, "version"),
                             "java": capture("java", "--version").splitlines()[0],
                             "postgresImage": PG_IMAGE, "redisImage": REDIS_IMAGE},
            "backendRevision": args.backend_revision,
            "jarSha256": {jar.name: hashlib.sha256(jar.read_bytes()).hexdigest()
                          for jar in (args.core_jar, args.query_jar)},
            "singleWriterRequested": args.single_writer,
            "counts": {"dataNature": "SIMULATED", "raw": counts[2], "staging": 0,
                       "deduplicated": counts[0], "corePublic": counts[1], "queryProjected": projected[0],
                       "queryPublic": projected[1], "kuzuIndexed": int(manifest["works"]),
                       "distinctTitles": projected[3], "coreAndQueryDigest": projected[2],
                       "kuzuScholars": int(manifest["scholars"]), "kuzuAuthorships": int(manifest["authorships"])},
            "snapshot": {"id": snapshot, "revision": int(manifest["revision"]), "buildSeconds": round(build_seconds, 2),
                         "parquetExportSeconds": round(export_seconds, 2), "bloomBytes": len(bloom),
                         "redisGetbitCalls": redis_bit_checks},
            "load": {"vus": args.vus, "warmupSeconds": args.warmup, "steadySeconds": args.seconds,
                     "pgExit": pg_run.returncode, "k6Exit": k6_run.returncode, "kuzuP95Ms": args.kuzu_p95_ms},
            "resources": {"jvmHeapMiBPerService": 768, "corePeakRssBytes": peak_rss_bytes(core_pid),
                          "pgQueryPeakRssBytes": pg_peak_rss, "kuzuQueryPeakRssBytes": peak_rss_bytes(query_pid),
                          "kuzuBufferMiB": KUZU_BUFFER_MIB,
                          "kuzuSearchSlots": KUZU_SEARCH_SLOTS,
                          "dockerStats": capture("docker", "stats", "--no-stream", "--format", "{{json .}}", pg_id, redis_id).splitlines()},
        })
        if pg_run.returncode or k6_run.returncode:
            raise SystemExit(pg_run.returncode or k6_run.returncode)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for flag in ("core-jar", "query-jar", "k6", "out"):
        parser.add_argument(f"--{flag}", type=Path, required=True)
    parser.add_argument("--backend-revision", required=True, help="Git revision of both packaged services")
    parser.add_argument("--single-writer", action="store_true", help="Request the Core single-writer mode from PR #6")
    parser.add_argument("--rows", type=int, default=10000)
    parser.add_argument("--vus", type=int, default=20)
    parser.add_argument("--warmup", type=int, default=10)
    parser.add_argument("--seconds", type=int, default=20)
    parser.add_argument("--kuzu-p95-ms", type=int, default=500)
    args = parser.parse_args()
    if not 1000 <= args.rows <= 100000 or not 1 <= args.vus <= 500:
        parser.error("local rehearsal requires 1,000–100,000 rows and 1–500 VUs")
    if min(args.warmup, args.seconds, args.kuzu_p95_ms) < 1:
        parser.error("provide positive durations and a positive p95")
    for attr in ("core_jar", "query_jar", "k6"):
        setattr(args, attr, getattr(args, attr).resolve(strict=True))
    rehearse(args)


if __name__ == "__main__":
    main()
