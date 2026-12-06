"""Replay one paper shard group against a disposable local Core and PostgreSQL."""

import argparse
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import tempfile
import time

import psycopg


FIELDS = [
    "kind", "title", "doi", "venue", "publicationYear", "publishedDate", "preprintStatus",
    "abstractText", "authors", "topics", "sourceCategory", "citationCount", "citationSource",
    "fullTextOpenAccess", "fullTextUrl", "fullTextLicense",
]


def smoke(jar, manifest, group, pg_bin, scratch):
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    root = Path(tempfile.mkdtemp(prefix="cn-paper-intake-", dir=scratch))
    print(f"Isolated intake work directory: {root}", flush=True)
    pg_data = root / "pg"
    password = secrets.token_urlsafe(24)
    token = secrets.token_urlsafe(24)
    props = {
        key: value for key, value in os.environ.items()
        if not key.startswith(("PG", "CN_", "SPRING_", "SMTP_"))
    }
    props.update(SPRING_DATASOURCE_PASSWORD=password, SPRING_FLYWAY_PASSWORD=password,
                 CN_INGESTION_SERVICE_TOKEN=token, SMTP_ENABLED="false",
                 CN_BOOTSTRAP_ADMIN_PASSWORD=secrets.token_urlsafe(24))
    platform = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}

    def run(command, *, capture=False, timeout=90):
        result = subprocess.run([str(arg) for arg in command], check=True, cwd=root, env=props,
                                text=True, stdout=subprocess.PIPE if capture else None,
                                timeout=timeout, **platform)
        return result.stdout if capture else None

    def connect():
        return psycopg.connect(host="127.0.0.1", port=port, dbname="postgres",
                               user="cn_intake", password=password)

    password_file = root / "pg-password"
    password_file.write_text(password + "\n", encoding="ascii")
    try:
        run([pg_bin / "initdb", "-D", pg_data, "--username=cn_intake", f"--pwfile={password_file}",
             "--auth=scram-sha-256", "--no-locale", "--encoding=UTF8"], capture=True)
    finally:
        password_file.unlink()
    with (pg_data / "postgresql.conf").open("a", encoding="ascii") as config:
        config.write(f"\nlisten_addresses = '127.0.0.1'\nport = {port}\n"
                     "unix_socket_directories = ''\nshared_buffers = '24MB'\nmax_connections = 15\n")

    sources = json.loads(manifest.read_text(encoding="utf-8"))["sources"]
    jdbc = f"jdbc:postgresql://127.0.0.1:{port}/postgres"
    pg_ctl = pg_bin / "pg_ctl"
    core_log = root / "core.log"
    core = None
    try:
        run([pg_ctl, "-D", pg_data, "-l", root / "postgres.log", "-w", "-t", "15", "start"])
        with core_log.open("wb") as stream:
            core = subprocess.Popen([
                "java", "-Xmx320m", "-XX:ActiveProcessorCount=2", "-jar", str(jar),
                "--server.address=127.0.0.1", "--server.port=0", f"--spring.datasource.url={jdbc}",
                "--spring.datasource.username=cn_intake", "--spring.datasource.hikari.maximum-pool-size=4",
                "--spring.datasource.hikari.minimum-idle=1", f"--spring.flyway.url={jdbc}",
                "--spring.flyway.user=cn_intake", "--cn.outbox.dispatcher-enabled=false",
                "--management.health.redis.enabled=false",
                f"--cn.storage.claim-evidence-dir={root / 'proofs'}",
                f"--cn.storage.scholar-avatar-dir={root / 'avatars'}",
            ], cwd=root, env=props, stdout=stream, stderr=subprocess.STDOUT, **platform)
            deadline = time.monotonic() + 50
            while time.monotonic() < deadline and core.poll() is None:
                match = re.search(r"Tomcat started on port (\d+)", core_log.read_text(errors="replace"))
                if match:
                    break
                time.sleep(0.25)
            else:
                raise RuntimeError("Core did not start")

            with connect() as db:
                for code in sources:
                    db.execute("""
                        INSERT INTO raw_source_config(id,source_code,display_name,enabled,
                          license_scope,base_url,config_version,allowed_fields)
                        VALUES (%s,%s,%s,true,'isolated-test','https://example.invalid',1,%s::jsonb)
                        ON CONFLICT (source_code) DO UPDATE SET enabled=true, allowed_fields=EXCLUDED.allowed_fields
                        """, (f"fixture-{code}", code, code, json.dumps(FIELDS)))

            importer = Path(__file__).resolve().parents[1] / "local" / "import-paper-parquet.py"
            command = [sys.executable, importer, manifest, "--group", group,
                       "--core-url", f"http://127.0.0.1:{match[1]}"]
            for code in sources:
                command.extend(["--source", f"{code}=1"])
            first = json.loads(run([*command, "--checkpoint", root / "intake.sqlite"], capture=True, timeout=180))
            resumed = json.loads(run([*command, "--checkpoint", root / "intake.sqlite"], capture=True))
            replay = json.loads(run([*command, "--checkpoint", root / "replay.sqlite"], capture=True, timeout=180))
            assert first["validated"] > 0 and first["rejected"] == 0, first
            assert resumed == first, resumed
            assert replay["duplicate"] == first["validated"] and replay["accepted"] == 0, replay
            with connect() as db:
                assert db.execute("SELECT count(*) FROM raw_source_record").fetchone()[0] == first["validated"]
            print(json.dumps({"firstRun": first, "replay": replay}, ensure_ascii=False))
    except Exception:
        if core_log.exists():
            print("\n".join(core_log.read_text(errors="replace").splitlines()[-20:]), file=sys.stderr)
        raise
    finally:
        if core is not None:
            core.terminate()
            try:
                core.wait(timeout=10)
            except subprocess.TimeoutExpired:
                core.kill()
                core.wait(timeout=5)
        if (pg_data / "postmaster.pid").exists():
            run([pg_ctl, "-D", pg_data, "-m", "fast", "-w", "-t", "15", "stop"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--core-jar", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--group", required=True)
    parser.add_argument("--pg-bin", type=Path, required=True)
    parser.add_argument("--scratch", type=Path, required=True)
    args = parser.parse_args()
    args.scratch.mkdir(parents=True, exist_ok=True)
    smoke(args.core_jar.resolve(strict=True), args.manifest.resolve(strict=True), args.group,
          args.pg_bin.resolve(strict=True), args.scratch.resolve(strict=True))


if __name__ == "__main__":
    main()
