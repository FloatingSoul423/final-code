"""Verify the canonical Core detail response on the same synthetic works."""

import argparse
import json
import os
from pathlib import Path
import socket
from time import monotonic, sleep

import psycopg

from run_query_baseline import query_peer, read


def wait_for(check, description):
    deadline = monotonic() + 60
    while monotonic() < deadline:
        result = check()
        if result:
            return result
        sleep(0.25)
    raise RuntimeError(f"Timed out waiting for {description}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    root = args.output.resolve().parent
    password = os.environ["CN_KUZU_SMOKE_PG_PASSWORD"]
    settings = dict(host="127.0.0.1", port=args.pg_port, user="cn_smoke", dbname="cn_kuzu_smoke", password=password)
    environment = {key: value for key, value in os.environ.items()
                   if not key.startswith(("CN_", "SPRING_", "PG", "SMTP_"))}
    environment.update(SPRING_DATASOURCE_PASSWORD=password, SPRING_FLYWAY_PASSWORD=password)
    url = f"jdbc:postgresql://127.0.0.1:{args.pg_port}/cn_kuzu_smoke"
    with socket.socket() as unused_redis:
        unused_redis.bind(("127.0.0.1", 0))
        options = {
            "--server.address": "127.0.0.1", "--server.port": "0",
            "--spring.datasource.url": url, "--spring.datasource.username": "cn_smoke",
            "--spring.flyway.url": url, "--spring.flyway.user": "cn_smoke",
            "--spring.data.redis.host": "127.0.0.1",
            "--spring.data.redis.port": unused_redis.getsockname()[1],
            "--management.health.redis.enabled": "false",
        }
        with query_peer(["java", "-Xmx384m", "-XX:ActiveProcessorCount=1", "-jar", str(args.jar.resolve())],
                        environment, root, wait_for, "core-detail", options) as port:
            with psycopg.connect(**settings) as connection:
                connection.execute("""
                    INSERT INTO core_achievement
                        (id, type, title, title_norm, data_nature, visibility, effective_status, publication_year, year_precision)
                    VALUES
                        ('paper-real','PAPER','Graph indexing','graph indexing','REAL','PUBLIC','EFFECTIVE',2023,'YEAR'),
                        ('paper-demo','PAPER','Graph analytics','graph analytics','SIMULATED','PUBLIC','EFFECTIVE',2024,'YEAR'),
                        ('paper-hidden','PAPER','Graph runtime','graph runtime','REAL','HIDDEN','EFFECTIVE',2023,'YEAR');
                    INSERT INTO core_paper (achievement_id, abstract_text)
                    VALUES ('paper-real', 'Synthetic abstract for the detail comparison'),
                           ('paper-demo', NULL),
                           ('paper-hidden', NULL);
                    """)
            base = "/api/v1/public/achievements/"
            results = {name: read(port, base + name) for name in ("paper-real", "paper-demo", "paper-hidden")}
            assert [result["status"] for result in results.values()] == [200, 200, 404], results
            assert results["paper-real"]["body"]["data"]["id"] == "paper-real"
    args.output.write_text(json.dumps(results, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("Core PostgreSQL detail fixture passed:", args.output, flush=True)


if __name__ == "__main__":
    main()
