#!/usr/bin/env python3
"""Run the public search and graph contracts against disposable PG, Kùzu and Redis."""

from pathlib import Path
from runpy import run_path


if __name__ == "__main__":
    fixture = Path(__file__).resolve().parents[2] / "ops" / "verify" / "kuzu-isolated-smoke.py"
    run_path(str(fixture))["main"](require_redis=True)
