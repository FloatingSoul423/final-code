"""Smoke-test the packaged Query service with a disposable PostgreSQL and Core fixture."""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.cookiejar import CookieJar
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import tempfile
from threading import Thread
import time
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, HTTPCookieProcessor, ProxyHandler, Request, build_opener, urlopen

import psycopg
import pyarrow as pa
import pyarrow.parquet as pq


FIXTURE = """
INSERT INTO qry_achievement
    (generation, achievement_id, type, title, title_norm, data_nature, visibility, effective_status,
     aggregate_version, revision, publication_year)
VALUES
    ('gen0001', 'paper-real', 'PAPER', 'Graph indexing', 'graph indexing', 'REAL', 'PUBLIC', 'EFFECTIVE', 1, 10, 2023),
    ('gen0001', 'paper-demo', 'PAPER', 'Graph analytics', 'graph analytics', 'SIMULATED', 'PUBLIC', 'EFFECTIVE', 1, 10, 2024),
    ('gen0001', 'paper-hidden', 'PAPER', 'Graph runtime', 'graph runtime', 'REAL', 'PRIVATE', 'EFFECTIVE', 1, 10, 2023);
INSERT INTO qry_contribution (generation, achievement_id, scholar_id, role, relation_state)
VALUES
    ('gen0001', 'paper-real', 'confirmed-1', 'AUTHOR', 'AUTO'),
    ('gen0001', 'paper-real', 'confirmed-2', 'AUTHOR', 'SELF_CONFIRMED'),
    ('gen0001', 'paper-real', 'pending', 'AUTHOR', 'PENDING_VERIFY'),
    ('gen0001', 'paper-hidden', 'hidden-author', 'AUTHOR', 'AUTO');
INSERT INTO qry_achievement_topic (generation, achievement_id, topic_id, canonical_name)
VALUES ('gen0001', 'paper-real', 'topic-graph', 'Graph');
INSERT INTO qry_contribution_org (generation, achievement_id, scholar_id, organization)
VALUES ('gen0001', 'paper-real', 'confirmed-1', 'Lab A');
INSERT INTO qry_coauthor_edge (generation, achievement_id, scholar_a, scholar_b)
VALUES ('gen0001', 'paper-real', 'confirmed-1', 'confirmed-2');
UPDATE qry_consumer_state
SET received_revision = 10, highest_seen_revision = 10, published_revision = 10
WHERE consumer_id = 'query';
"""

FULL_TEXT_FIXTURE = """
INSERT INTO raw_source_config(id, source_code, display_name, license_scope, base_url, allowed_fields)
VALUES ('smoke-source', 'smoke-source', 'Fixture source', 'CC-BY-4.0', 'https://papers.example',
        '["fullTextUrl","fullTextLicense","fullTextOpenAccess"]');
INSERT INTO core_achievement(id, type, title, title_norm, data_nature, visibility, effective_status)
VALUES ('smoke-full-text', 'PAPER', 'Graph full text', 'graph full text', 'SIMULATED', 'PUBLIC', 'EFFECTIVE');
INSERT INTO core_paper(achievement_id) VALUES ('smoke-full-text');
INSERT INTO raw_source_record(id, source_id, source_record_id, content_fingerprint,
                              payload, data_nature, fetched_at, catalog_revision)
VALUES ('smoke-record', 'smoke-source', 'article', 'fixture',
        '{"fullTextOpenAccess":true,"fullTextUrl":"https://papers.example/article","fullTextLicense":"CC-BY-4.0"}',
        'SIMULATED', now(), 1);
INSERT INTO core_achievement_source(id, achievement_id, source_record_id, source_id, received_at)
VALUES ('smoke-link', 'smoke-full-text', 'smoke-record', 'smoke-source', now());
"""

@contextmanager
def core_fixture(export_projection=None):
    revision = [10]

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            url = urlsplit(self.path)
            if url.path == "/internal/v1/public-barrier":
                data = {"catalogRevision": revision[0], "requiredPublicRevision": revision[0]}
            elif url.path == "/internal/v1/exports/public-projection" and export_projection is not None:
                data = export_projection(revision, int(parse_qs(url.query)["offset"][0]))
            else:
                self.send_error(404)
                return
            payload = json.dumps({"code": "OK", "data": data}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *_args):
            pass

    with HTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server.server_port, revision
        finally:
            server.shutdown()
            thread.join(timeout=5)


def poll(read, description):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        result = read()
        if result:
            return result
        time.sleep(0.25)
    raise RuntimeError(f"Timed out waiting for {description}")


def call(port, path, token=None, body=None, *, service="core"):
    url = f"http://127.0.0.1:{port}{path}"
    headers = {"X-Service-Name": service, "X-Service-Token": token} if token else {}
    if body is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(body).encode()
    try:
        response = urlopen(Request(url, data=body, headers=headers), timeout=5)
    except HTTPError as exc:
        response = exc
    with response:
        return response.status, json.load(response)


def request(port, query, token=None):
    return call(port, f"/internal/v1/maintenance/kuzu/search?q=graph{query}", token)


def assert_search(port, token, revision, nature, expected):
    status, payload = request(port, f"&dataNature={nature}", token)
    if status != 200:
        raise AssertionError(f"Expected successful Kùzu search, got {status}: {payload}")
    result = payload["data"]
    assert result["publishedRevision"] == revision
    assert result["dataNatureScope"] == nature
    assert {item["id"] for item in result["items"]} == expected


PATH_URL = "/api/v1/public/network/path?from=confirmed-1&to=confirmed-2"
INDEXED_URL = "/api/v1/public/search/indexed-achievements"
PG_SEARCH_URL = "/api/v1/public/search/achievements?q=graph"


def assert_pg_routes(port):
    status, search = call(port, PG_SEARCH_URL + "&dataNature=ALL")
    assert status == 200 and search["data"]["publishedRevision"] == 10, search
    assert {item["id"] for item in search["data"]["items"]} == {"paper-real", "paper-demo"}, search
    status, path = call(port, PATH_URL + "&topic=topic-graph&organization=Lab%20A")
    assert status == 200 and path["data"]["reachable"], path
    assert path["data"]["hopEvidence"][0]["workId"] == "paper-real", path
    return {field: path["data"][field] for field in ("path", "hops", "hopEvidence", "publishedRevision")}


def assert_cursor_conflicts(port, url, params, cursor):
    decoded = json.loads(base64.urlsafe_b64decode(cursor + "=" * (-len(cursor) % 4)))
    decoded["queryVersion"] = "different-version"
    modified = base64.urlsafe_b64encode(json.dumps(decoded).encode()).decode().rstrip("=")
    for changes in ({"cursor": modified}, {"cursor": cursor, "yearFrom": 2024}):
        status, failure = call(port, url + urlencode({**params, **changes}))
        assert status == 409 and failure["code"] == "VERSION_CONFLICT", failure


def assert_bloom(port, redis, bitmap, key):
    redis.set(key, bitmap, ex=300)
    assert call(port, INDEXED_URL + "/paper-real")[0] == 200
    before = redis.info("commandstats")["cmdstat_getbit"]["calls"]
    status, missing = call(port, INDEXED_URL + "/paper-does-not-exist")
    assert status == 404 and missing["code"] == "NOT_FOUND", missing
    assert redis.info("commandstats")["cmdstat_getbit"]["calls"] > before
    # A missing key or bad header must let lookup hit Kùzu.
    redis.delete(key)
    assert call(port, INDEXED_URL + "/paper-real")[0] == 200
    redis.set(key, b"bad-header", ex=300)
    assert call(port, INDEXED_URL + "/paper-real")[0] == 200
    # Leave a stale key that would wrongly exclude every work if reused at revision 11.
    redis.set(key, b"CNBLM001\x00", ex=300)
    assert call(port, INDEXED_URL + "/paper-real")[0] == 404


def assert_rebuild(port, token, revision, export_handler, fetch):
    work = {
        "id": "paper-rebuilt", "title": "Graph rebuilt view", "type": "PAPER",
        "dataNature": "REAL", "visibility": "PUBLIC", "effectiveStatus": "EFFECTIVE",
    }
    previous, = fetch("SELECT active_generation, published_revision FROM qry_consumer_state")
    attempts = []
    export_times = []

    def rebuild(export):
        attempts.clear()
        export_handler[0] = export
        status, response = call(port, "/internal/v1/maintenance/rebuild", token, {})
        assert status == 200 and response["code"] == "OK", response
        return response["data"]

    def page(barrier, offset, total, items):
        return {
            "catalogRevision": barrier[0], "requiredPublicRevision": barrier[0],
            "limit": 300, "offset": offset, "total": total, "items": items,
        }

    def moving(barrier, offset):
        attempts.append(offset)
        export_times.append(time.monotonic())
        barrier[0] += 1
        return page(barrier, offset, 1, [work])

    exhausted = rebuild(moving)
    assert exhausted["status"] == "ABORTED" and exhausted["attempts"] == 3, exhausted
    assert attempts == [0, 0, 0], attempts
    assert export_times[1] - export_times[0] >= 0.19 and export_times[2] - export_times[1] >= 0.39
    assert fetch("SELECT active_generation, published_revision FROM qry_consumer_state") == [previous]
    assert fetch("SELECT status FROM qry_generation WHERE status = 'FAILED'") == [("FAILED",)] * 3

    def malformed(barrier, offset):
        attempts.append(offset)
        return page(barrier, offset, 1, [{"id": "incomplete"}])

    invalid = rebuild(malformed)
    assert invalid["status"] == "ABORTED" and invalid["attempts"] == 1, invalid
    assert attempts == [0]
    assert fetch("SELECT active_generation, published_revision FROM qry_consumer_state") == [previous]

    def moves_once(barrier, offset):
        attempts.append(offset)
        if len(attempts) == 1:
            return page(barrier, offset, 2, [{**work, "id": "paper-partial-only"}])
        if len(attempts) == 2:
            barrier[0] += 1
        return page(barrier, offset, 1, [work])

    recovered = rebuild(moves_once)
    assert attempts == [0, 1, 0], attempts
    assert recovered["attempts"] == 2 and recovered["importedRows"] == 1, recovered
    assert recovered["publishedRevision"] == revision[0], recovered
    assert fetch("SELECT active_generation, published_revision FROM qry_consumer_state") == [
        (recovered["generation"], revision[0]),
    ]
    assert fetch("""
        SELECT achievement_id, g.status FROM qry_achievement a JOIN qry_generation g USING (generation)
        WHERE achievement_id IN ('paper-partial-only', 'paper-rebuilt') ORDER BY achievement_id
    """) == [("paper-partial-only", "FAILED"), ("paper-rebuilt", "READY")]
    assert fetch("SELECT status, count(*) FROM qry_rebuild_run GROUP BY status ORDER BY status") == [
        ("ABORTED", 5), ("SWITCHED", 1),
    ]


def assert_full_text(port, username, password, revoke):
    class NoRedirect(HTTPRedirectHandler):
        def redirect_request(self, *args, **kwargs):
            return None

    opener = build_opener(ProxyHandler({}), HTTPCookieProcessor(CookieJar()), NoRedirect())
    url = f"http://127.0.0.1:{port}/api/v1"

    def send(path, body=None, headers=None):
        request = Request(url + path, data=body, headers=headers or {})
        try:
            return opener.open(request, timeout=5)
        except HTTPError as error:
            return error

    path = "/public/achievements/smoke-full-text/full-text"
    with send(path) as denied:
        assert denied.status == 401, denied.status
    with send("/auth/csrf") as response:
        csrf = json.load(response)["data"]
    login = json.dumps({"username": username, "password": password}).encode()
    with send("/auth/login", login, {"Content-Type": "application/json", csrf["headerName"]: csrf["token"]}) as response:
        assert response.status == 200, response.status
    with send(path) as redirect:
        assert redirect.status == 302, redirect.status
        assert redirect.headers["Location"] == "https://papers.example/article"
        assert "no-store" in redirect.headers["Cache-Control"]
        assert redirect.headers["Referrer-Policy"] == "no-referrer"
    revoke()
    with send(path) as denied:
        assert denied.status == 404 and denied.headers.get("Location") is None, denied.status


def assert_core_export_snapshot(port, token, connection_settings):
    export_url = "/internal/v1/exports/public-projection?limit=300&offset=0"
    with ThreadPoolExecutor(max_workers=1) as requests:
        with psycopg.connect(**connection_settings) as writer, psycopg.connect(
                **connection_settings, autocommit=True) as monitor:
            writer.execute("LOCK TABLE evt_revision_counter IN ACCESS EXCLUSIVE MODE")
            old_revision, = writer.execute("SELECT current_revision FROM evt_revision_counter").fetchone()
            pending = requests.submit(call, port, export_url, token, service="query")
            # Core has read the work and is now blocked on the revision counter.
            poll(lambda: monitor.execute("""
                SELECT EXISTS (
                  SELECT 1 FROM pg_stat_activity WHERE datname=current_database()
                  AND query LIKE 'SELECT current_revision FROM evt_revision_counter%'
                  AND wait_event_type='Lock'
                )
            """).fetchone()[0], "Core export waiting on the revision counter")
            writer.execute("UPDATE core_achievement SET title='Graph updated' WHERE id='smoke-full-text'")
            writer.execute("UPDATE evt_revision_counter SET current_revision=current_revision+1")
        status, original = pending.result(timeout=10)
    assert status == 200 and original["data"]["catalogRevision"] == old_revision, original
    assert [work["title"] for work in original["data"]["items"]] == ["Graph full text"], original
    status, fresh = call(port, export_url, token, service="query")
    assert status == 200 and fresh["data"]["catalogRevision"] == old_revision + 1, fresh
    assert [work["title"] for work in fresh["data"]["items"]] == ["Graph updated"], fresh


def smoke(
    jar: Path, exporter: Path, pg_bin: Path | None, parent: Path,
    k6: Path | None = None, *, pg_service_port: int | None = None, redis_service_port: int | None = None,
    core_jar: Path | None = None,
):
    parent.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix="cn-kuzu-smoke-", dir=parent)).resolve()
    print(f"Smoke test work directory: {root}", flush=True)
    database = root / "pg"
    token = secrets.token_urlsafe(24)
    if pg_service_port is None:
        with socket.socket() as port_probe:
            port_probe.bind(("127.0.0.1", 0))
            pg_port = port_probe.getsockname()[1]
        pg_database = "postgres"
        password = secrets.token_urlsafe(24)
    else:
        pg_port = pg_service_port
        pg_database = "cn_kuzu_smoke"
        password = os.environ["CN_KUZU_SMOKE_PG_PASSWORD"]
    connection_settings = {
        "host": "127.0.0.1", "port": pg_port, "user": "cn_smoke",
        "dbname": pg_database, "password": password, "connect_timeout": 5,
    }

    environment = {
        key: value for key, value in os.environ.items()
        if not key.startswith(("PG", "SPRING_", "CN_", "SMTP_"))
    }
    environment.update(
        PGHOST="127.0.0.1", PGPORT=str(pg_port), PGUSER="cn_smoke",
        PGDATABASE=pg_database, PGPASSWORD=password, SMTP_ENABLED="false",
        SPRING_DATASOURCE_PASSWORD=password, SPRING_FLYWAY_PASSWORD=password,
        CN_QUERY_INBOUND_CORE_TOKEN=token,
    )
    platform = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}

    def run(args, *, capture=False, extra_env=None):
        result = subprocess.run(
            [str(arg) for arg in args], cwd=root, env={**environment, **(extra_env or {})}, timeout=90, check=True,
            text=True, stdout=subprocess.PIPE if capture else None, **platform,
        )
        return result.stdout.strip() if capture else None

    pg_ctl = None
    if pg_bin is not None:
        pg_ctl = pg_bin / "pg_ctl"
        password_file = root / "pg-password"
        password_file.write_text(password + "\n", encoding="ascii")
        try:
            run([
                pg_bin / "initdb", "-D", database, "--username=cn_smoke", f"--pwfile={password_file}",
                "--auth-local=scram-sha-256", "--auth-host=scram-sha-256", "--no-locale", "--encoding=UTF8",
            ], capture=True)
        finally:
            password_file.unlink()

        config_path = database / "postgresql.conf"
        with config_path.open("a", encoding="ascii") as config:
            config.write(
                f"\nlisten_addresses = '127.0.0.1'\nport = {pg_port}"
                "\nunix_socket_directories = ''\nshared_buffers = '24MB'\nmax_connections = 12\n"
            )
    else:
        with psycopg.connect(**connection_settings) as connection:
            if connection.info.server_version // 10000 != 16:
                raise RuntimeError("Kùzu smoke requires a PostgreSQL 16 service")
            occupied, = connection.execute("""
                SELECT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_namespace
                    WHERE nspname NOT IN ('information_schema', 'public') AND nspname !~ '^pg_'
                    UNION ALL
                    SELECT 1 FROM pg_catalog.pg_class WHERE relnamespace = 'public'::regnamespace
                )
                """).fetchone()
            if occupied:
                raise RuntimeError("Kùzu smoke requires a fresh cn_kuzu_smoke database")

    java = ["java", "-Xmx224m", "-XX:ActiveProcessorCount=1", f"-Djava.io.tmpdir={root}"]
    builder = [
        *java, "-Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder",
        "-cp", jar, "org.springframework.boot.loader.launch.PropertiesLauncher",
    ]
    snapshots = root / "snapshots"
    log_path = root / "query.log"

    def publish(works, scholars, authorships):
        output = Path(run([sys.executable, exporter, root / "exports", "--shard-rows", 1], capture=True))
        manifest = output / "manifest.properties"
        lines = dict(line.split("=", 1) for line in manifest.read_text().splitlines())
        assert [int(lines[key]) for key in ("works", "scholars", "authorships")] == [works, scholars, authorships]
        embeddings = output / "embeddings"
        embeddings.mkdir()
        pq.write_table(pa.table({
            "id": ["paper-real", "paper-demo"],
            "embedding": pa.array([[1, 0, 0], [0, 1, 0]], type=pa.list_(pa.float32(), 3)),
        }), embeddings / "part-000.parquet", compression="zstd")
        with manifest.open("a", encoding="ascii") as stream:
            stream.write("embedding_model=fixture-v1\nembedding_dimension=3\nembeddings=2\n")
        snapshot = run([*builder, "build", snapshots, output, "128"], capture=True)
        bitmap = root / "work-ids.bloom"
        bloom_key = run([
            sys.executable, exporter.with_name("build-kuzu-id-bloom.py"), output, snapshot, bitmap,
        ], capture=True)
        assert bloom_key == f"cn:query:kuzu:bloom:v1:{snapshot}:{lines['revision']}"
        bloom_bitmap = bitmap.read_bytes()
        assert bloom_bitmap == b"CNBLM001\x0a\xf5\x54"
        run([*builder, "publish", snapshots, snapshot, "128"])
        return bloom_key, bloom_bitmap

    def seed(statement):
        with psycopg.connect(**connection_settings) as connection:
            connection.execute(statement)

    def fetch(statement):
        with psycopg.connect(**connection_settings) as connection:
            return connection.execute(statement).fetchall()

    redis = None
    if redis_service_port is not None:
        from redis import Redis

        redis = Redis(host="127.0.0.1", port=redis_service_port, socket_timeout=2)
        assert redis.ping()

    url = f"jdbc:postgresql://127.0.0.1:{pg_port}/{pg_database}"

    def service_args(jar, jdbc_url):
        return [
            "-jar", str(jar), "--server.address=127.0.0.1", "--server.port=0",
            f"--spring.datasource.url={jdbc_url}", "--spring.datasource.username=cn_smoke",
            "--spring.datasource.hikari.maximum-pool-size=4", "--spring.datasource.hikari.minimum-idle=1",
            f"--spring.flyway.url={jdbc_url}", "--spring.flyway.user=cn_smoke",
            "--management.health.redis.enabled=false", "--logging.charset.console=UTF-8",
        ]

    @contextmanager
    def service_port(process, log_path):
        def read_log():
            return log_path.read_text(encoding="utf-8", errors="replace")

        def read_port():
            if process.poll() is not None:
                raise RuntimeError(f"{log_path.stem} exited during startup")
            return re.search(r"Tomcat started on port (\d+)", read_log())

        try:
            yield int(poll(read_port, f"{log_path.stem} startup")[1])
        except Exception:
            print("\n".join(read_log().splitlines()[-35:]), file=sys.stderr)
            raise
        finally:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)

    @contextmanager
    def start_query(core_port, mode, log_path, *, kuzu=True, incremental=False):
        redis_args = [] if redis is None else [
            "--cn.query.kuzu.id-bloom-enabled=true",
            f"--spring.data.redis.port={redis_service_port}",
            "--spring.data.redis.password=",
        ]
        with log_path.open("wb") as log:
            process = subprocess.Popen(
                [*java, *service_args(jar, url),
                 "--management.endpoints.web.exposure.include=health,info,prometheus",
                 "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.neo4j.Neo4jAutoConfiguration",
                 f"--cn.core.base-url=http://127.0.0.1:{core_port}",
                 "--cn.projection.worker-enabled=false", f"--cn.query.kuzu.enabled={str(kuzu).lower()}",
                 f"--cn.query.kuzu.incremental-enabled={str(incremental).lower()}",
                 "--cn.query.kuzu.incremental-interval-ms=250", "--cn.query.kuzu.public-search-enabled=true",
                 f"--cn.query.graph.query.mode={mode}", "--cn.query.graph.query.shadow-compare-async=false",
                 "--logging.level.com.cognitanexus.query.network.application.NetworkQueryRouter=DEBUG",
                 f"--cn.query.kuzu.snapshot-root={snapshots}", "--cn.query.kuzu.buffer-mib=128",
                 *redis_args, "--cn.query.kuzu.reload-interval-ms=250"],
                env=environment, cwd=root, stdout=log, stderr=subprocess.STDOUT, **platform,
            )
            with service_port(process, log_path) as port:
                yield port, process.args

    def smoke_core():
        db_name = "cn_kuzu_core_smoke"
        # The caller has provisioned an isolated PostgreSQL service for the smoke suite.
        with psycopg.connect(**connection_settings, autocommit=True) as connection:
            connection.execute("CREATE DATABASE cn_kuzu_core_smoke")
        core_connection = {**connection_settings, "dbname": db_name}
        core_url = f"jdbc:postgresql://127.0.0.1:{pg_port}/{db_name}"
        username, password = "smoke-admin", "Smoke3!" + secrets.token_urlsafe(12)

        def revoke():
            with psycopg.connect(**core_connection) as connection:
                connection.execute("UPDATE raw_source_config SET display_license_status='REVOKED', "
                                   "display_license_changed_at=now() "
                                   "WHERE id='smoke-source'")

        command = [
            *java, *service_args(core_jar, core_url),
            "--cn.outbox.dispatcher-enabled=false",
            "--cn.catalog.full-text.allowed-hosts=papers.example",
            "--cn.catalog.full-text.allowed-licenses=CC-BY-4.0",
            f"--spring.data.redis.port={redis_service_port}", "--spring.data.redis.password=",
            f"--spring.session.redis.namespace=cn:smoke:{secrets.token_hex(8)}",
        ]
        core_env = {
            **environment,
            "CN_BOOTSTRAP_ADMIN_USERNAME": username, "CN_BOOTSTRAP_ADMIN_PASSWORD": password,
            "CN_QUERY_SERVICE_TOKEN": token,
        }
        core_log = root / "core-full-text.log"
        with core_log.open("wb") as log:
            process = subprocess.Popen(command, env=core_env, cwd=root, stdout=log,
                                       stderr=subprocess.STDOUT, **platform)
            with service_port(process, core_log) as port:
                with psycopg.connect(**core_connection) as connection:
                    connection.execute(FULL_TEXT_FIXTURE)
                    poll(lambda: connection.execute(
                        "SELECT 1 FROM iam_account WHERE username=%s", (username,)).fetchone(), "Core bootstrap")
                assert_core_export_snapshot(port, token, core_connection)
                assert_full_text(port, username, password, revoke)

    export_handler = [None]

    def export_projection(revision, offset):
        if export_handler[0] is None:
            raise AssertionError("Unexpected request to the Core export fixture")
        return export_handler[0](revision, offset)

    bloom_key = None
    try:
        if pg_ctl is not None:
            run([pg_ctl, "-D", database, "-l", root / "postgres.log", "-w", "-t", "15", "start"])
        with core_fixture(export_projection if redis is not None else None) as (core_port, revision):
            if redis is not None:
                fallback_log = root / "query-fallback.log"
                with start_query(core_port, "KUZU_WITH_PG_FALLBACK", fallback_log) as (port, _):
                    seed(FIXTURE)
                    assert request(port, "", token)[0] == 503  # Kùzu has no baseline yet.
                    pg_path = assert_pg_routes(port)
                    assert "已降级到 PostgreSQL" in fallback_log.read_text(encoding="utf-8")
                with start_query(core_port, "POSTGRES_ONLY", root / "query-pg.log", kuzu=False) as (port, _):
                    assert call(port, INDEXED_URL + "?q=graph")[0] == 404
                    assert assert_pg_routes(port) == pg_path
                bloom_key, bitmap = publish(2, 2, 2)
                shadow_log = root / "query-shadow.log"
                with start_query(core_port, "KUZU_SHADOW_COMPARE", shadow_log) as (port, _):
                    poll(lambda: request(port, "", token)[0] == 200, "shadow Kùzu snapshot")
                    assert assert_pg_routes(port) == pg_path
                    assert "新旧查询对照一致" in shadow_log.read_text(encoding="utf-8")
            # The baseline runner reuses this command to start a PostgreSQL-only peer.
            with start_query(core_port, "KUZU_STRICT", log_path, incremental=True) as (port, launch):
                assert request(port, "")[0] == 403
                if redis is None:
                    seed(FIXTURE)
                    assert request(port, "", token)[0] == 503
                    bloom_key, bitmap = publish(2, 2, 2)
                poll(lambda: request(port, "", token)[0] == 200, "initial Kùzu snapshot")
                assert_search(port, token, 10, "REAL", {"paper-real"})
                assert_search(port, token, 10, "ALL", {"paper-real", "paper-demo"})
                indexed_url = INDEXED_URL + "/"
                status, lookup = call(port, indexed_url + "paper-real")
                assert status == 200 and lookup["data"]["publishedRevision"] == 10, lookup
                assert call(port, indexed_url + "paper-demo")[0] == 404
                assert call(port, indexed_url + "paper-demo?dataNature=ALL")[0] == 200
                assert call(port, indexed_url + "paper-hidden")[0] == 404
                vector_url = "/internal/v1/maintenance/kuzu/similar"
                vector = {"model": "fixture-v1", "embedding": [1, 0, 0], "limit": 2}
                assert call(port, vector_url, body=vector)[0] == 403
                status, real_neighbors = call(port, vector_url, token, vector)
                assert status == 200, real_neighbors
                assert [item["id"] for item in real_neighbors["data"]["items"]] == ["paper-real"]
                status, all_neighbors = call(port, vector_url, token, {**vector, "dataNature": "ALL"})
                assert status == 200, all_neighbors
                assert [item["id"] for item in all_neighbors["data"]["items"]] == ["paper-real", "paper-demo"]
                assert call(port, vector_url, token, {**vector, "model": "other-model"})[0] == 400
                assert call(port, vector_url, token, {**vector, "embedding": [0, 0, 0]})[0] == 400
                search_url = INDEXED_URL + "?"
                search_params = {"q": "graph", "dataNature": "ALL", "limit": 1}
                status, first_page = call(port, search_url + urlencode(search_params))
                assert status == 200, first_page
                cursor = first_page["data"]["nextCursor"]
                status, second_page = call(port, search_url + urlencode({**search_params, "cursor": cursor}))
                assert status == 200, second_page
                assert second_page["data"].get("nextCursor") is None
                items = first_page["data"]["items"] + second_page["data"]["items"]
                assert {item["id"] for item in items} == {"paper-real", "paper-demo"}
                assert_cursor_conflicts(port, search_url, search_params, cursor)
                status, scoped_search = call(port, search_url + urlencode({
                    "q": "graph", "topic": "topic-graph", "organization": "Lab A",
                }))
                assert status == 200 and [item["id"] for item in scoped_search["data"]["items"]] == ["paper-real"]
                status, by_year = call(port, search_url + urlencode({
                    "q": "graph", "dataNature": "ALL", "yearFrom": 2024, "yearTo": 2024,
                }))
                assert status == 200 and [item["id"] for item in by_year["data"]["items"]] == ["paper-demo"], by_year
                assert call(port, search_url + "q=graph&yearFrom=2024&yearTo=2023")[0] == 400
                path_url = PATH_URL
                status, path = call(port, path_url + "&topic=topic-graph&organization=Lab%20A")
                assert status == 200 and path["data"]["reachable"], path
                assert path["data"]["hopEvidence"][0]["workId"] == "paper-real", path
                status, filtered = call(port, path_url + "&topic=unrelated-topic")
                assert status == 200 and not filtered["data"]["reachable"], filtered
                if redis is not None:
                    assert_bloom(port, redis, bitmap, bloom_key)

                if k6 is not None:
                    cases = root / "load-cases.json"
                    cases.write_text(json.dumps([
                        {"kind": "search", "q": "graph", "dataNature": "ALL"},
                        {"kind": "work", "id": "paper-demo", "dataNature": "SIMULATED"},
                        {"kind": "work", "id": "paper-hidden", "dataNature": "ALL", "expectedStatus": 404},
                        {"kind": "path", "from": "confirmed-1", "to": "confirmed-2", "dataNature": "ALL"},
                    ]), encoding="utf-8")
                    scenario = exporter.parents[2] / "tests" / "perf" / "load-kuzu.js"
                    summary = run([k6, "run", "--quiet", scenario], capture=True, extra_env={
                        "K6_NO_USAGE_REPORT": "true",
                        "CN_TEST_QUERY_URL": f"http://127.0.0.1:{port}",
                        "CN_TEST_CASES": str(cases), "CN_TEST_VUS": "2",
                        "CN_TEST_RAMP": "1s", "CN_TEST_DURATION": "2s",
                    })
                    print(summary, flush=True)

                event = {
                    "consumerId": "query", "events": [{
                        "eventId": "smoke-claim-before-withdrawal", "eventType": "ClaimDecided",
                        "schemaVersion": 1, "catalogRevision": 11, "payload": {},
                    }],
                }
                revision[0] = 11
                status, receipt = call(port, "/internal/v1/inbox/batches", token, event)
                assert status == 200 and receipt["data"]["publishedRevision"] == 11, receipt
                poll(lambda: request(port, "", token)[0] == 200, "empty revision for current vector index")
                status, still_current = call(port, vector_url, token, vector)
                assert status == 200 and still_current["data"]["publishedRevision"] == 11, still_current
                assert [item["id"] for item in still_current["data"]["items"]] == ["paper-real"]
                if redis is not None:
                    assert call(port, indexed_url + "paper-real")[0] == 200  # Stale all-zero bitmap.
                    current_key = bloom_key.rsplit(":", 1)[0] + ":11"
                    redis.rpush(current_key, "fixture wrong-type response")
                    try:
                        assert call(port, indexed_url + "paper-real")[0] == 200
                    finally:
                        redis.delete(current_key)

                revision[0] = 12
                status, failure = request(port, "", token)
                assert status == 503 and failure["code"] == "VIEW_UPDATING"
                for public_url in (search_url + "q=graph", indexed_url + "paper-real", PG_SEARCH_URL):
                    status, failure = call(port, public_url)
                    assert status == 503 and failure["code"] == "VIEW_UPDATING", failure
                event["events"] = [{
                        "eventId": "smoke-tighten", "eventType": "PublicVisibilityTightened",
                        "schemaVersion": 1, "catalogRevision": 12,
                        "payload": {"achievementId": "paper-real"},
                }]
                status, receipt = call(port, "/internal/v1/inbox/batches", token, event)
                assert status == 200 and receipt["data"]["publishedRevision"] == 12, receipt
                poll(lambda: request(port, "", token)[0] == 200, "incrementally updated Kùzu snapshot")
                assert_search(port, token, 12, "ALL", {"paper-demo"})
                assert call(port, indexed_url + "paper-real")[0] == 404
                status, stale_vector = call(port, vector_url, token, vector)
                assert status == 503 and stale_vector["code"] == "VIEW_UPDATING", stale_vector
                status, expired = call(port, search_url + urlencode({**search_params, "cursor": cursor}))
                assert status == 409 and expired["code"] == "VERSION_CONFLICT", expired
                status, after_withdrawal = call(port, path_url)
                assert status == 200 and not after_withdrawal["data"]["reachable"], after_withdrawal
                status, duplicate = call(port, "/internal/v1/inbox/batches", token, event)
                assert status == 200 and duplicate["data"]["duplicated"] == 1, duplicate

                event["events"] = [{
                    "eventId": "smoke-upsert", "eventType": "CatalogChangeCommitted",
                    "schemaVersion": 1, "catalogRevision": 13,
                    "payload": {
                        "changeKind": "UPSERT", "achievementId": "paper-added", "type": "PAPER",
                        "title": "Graph optimization", "dataNature": "REAL", "visibility": "PUBLIC",
                        "effectiveStatus": "EFFECTIVE", "publicationYear": 2025,
                    },
                }, {
                    "eventId": "smoke-claim", "eventType": "ClaimDecided",
                    "schemaVersion": 1, "catalogRevision": 14, "payload": {},
                }]
                revision[0] = 14
                status, receipt = call(port, "/internal/v1/inbox/batches", token, event)
                assert status == 200 and receipt["data"]["publishedRevision"] == 14, receipt
                poll(lambda: request(port, "", token)[0] == 200, "Kùzu upsert and empty revision")
                assert_search(port, token, 14, "REAL", {"paper-added"})
                status, new_year = call(port, search_url + "q=graph&yearFrom=2025&yearTo=2025")
                assert status == 200 and [item["id"] for item in new_year["data"]["items"]] == ["paper-added"], new_year
                status, still_stale = call(port, vector_url, token, vector)
                assert status == 503 and still_stale["code"] == "VIEW_UPDATING", still_stale

                event["events"] = [{
                    "eventId": "smoke-unsupported", "eventType": "UnsupportedFixtureEvent",
                    "schemaVersion": 1, "catalogRevision": 15, "payload": {},
                }]
                status, isolated = call(port, "/internal/v1/inbox/batches", token, event)
                assert status == 200 and isolated["data"]["publishedRevision"] == 14, isolated
                assert isolated["data"]["isolated"] == 1, isolated

                # A publication without the corresponding capture marker requires a new baseline.
                seed("UPDATE qry_consumer_state SET published_revision=15 WHERE consumer_id='query'")
                def scrape_after_gap():
                    try:
                        with urlopen(f"http://127.0.0.1:{port}/actuator/prometheus", timeout=5) as response:
                            sample = response.read().decode()
                    except TimeoutError:
                        return None
                    blocked = re.search(r'^cn_kuzu_replay_total\{outcome="blocked"\}\s+(\d+)', sample, re.M)
                    if blocked and int(blocked[1]) > 0 and "cn_kuzu_source_revision 15.0" in sample:
                        return sample
                    return None

                metrics = poll(scrape_after_gap, "Prometheus replay gap and source watermark")
                assert "cn_kuzu_projection_revision 14.0" in metrics
                assert "cn_kuzu_search_duration_seconds_bucket" in metrics
                assert "cn_query_inbox_publish_lag 1.0" in metrics
                assert "cn_query_inbox_isolated_total 1.0" in metrics
                assert "cn_query_internal_denied_total 2.0" in metrics
                assert request(port, "", token)[0] == 503
                if redis is not None:
                    assert_rebuild(port, token, revision, export_handler, fetch)
        if core_jar is not None:
            smoke_core()
    finally:
        if pg_ctl is not None and (database / "postmaster.pid").exists():
            run([pg_ctl, "-D", database, "-m", "fast", "-w", "-t", "15", "stop"])
        if redis is not None:
            try:
                if bloom_key is not None:
                    redis.delete(bloom_key)
            finally:
                redis.close()
    print("PASS: PostgreSQL export, Kuzu BM25/HNSW, Inbox replay, authorization, revocation, metrics and gap rejection")
    if redis is not None:
        print("PASS: public cursor, live Bloom, PostgreSQL fallback, Kuzu shadow parity and rebuild retry")
    if core_jar is not None:
        print("PASS: Core full-text HTTP 302, license revocation and export snapshot under concurrent writes")


def main(*, require_redis=False):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("exporter", type=Path)
    parser.add_argument("scratch_parent", type=Path)
    postgres = parser.add_mutually_exclusive_group(required=True)
    postgres.add_argument("--pg-bin", type=Path, help="directory containing local PostgreSQL binaries")
    postgres.add_argument("--pg-service-port", type=int, help="port of a disposable PostgreSQL 16 service on loopback")
    parser.add_argument("--k6-bin", type=Path)
    parser.add_argument("--redis-service-port", type=int, required=require_redis,
                        help="port of a disposable Redis service on loopback (extended checks)")
    parser.add_argument("--core-jar", type=Path, required=require_redis, help="packaged Core service for full-text HTTP checks")
    args = parser.parse_args()
    if args.pg_service_port is not None:
        if not 1 <= args.pg_service_port <= 65535:
            parser.error("--pg-service-port must be between 1 and 65535")
        if not os.environ.get("CN_KUZU_SMOKE_PG_PASSWORD"):
            parser.error("--pg-service-port requires CN_KUZU_SMOKE_PG_PASSWORD")
    if args.redis_service_port is not None and not 1 <= args.redis_service_port <= 65535:
        parser.error("--redis-service-port must be between 1 and 65535")
    if args.core_jar is not None and args.redis_service_port is None:
        parser.error("--core-jar requires --redis-service-port")
    smoke(args.jar.resolve(strict=True), args.exporter.resolve(strict=True),
          args.pg_bin.resolve(strict=True) if args.pg_bin else None, args.scratch_parent.resolve(),
          args.k6_bin.resolve(strict=True) if args.k6_bin else None, pg_service_port=args.pg_service_port,
          redis_service_port=args.redis_service_port,
          core_jar=args.core_jar.resolve(strict=True) if args.core_jar else None)


if __name__ == "__main__":
    main()
