"""Build the optional Redis bitmap for a specific Kuzu export and snapshot UUID."""

import argparse
import hashlib
import os
from pathlib import Path
import tempfile
from uuid import UUID

import pyarrow.parquet as pq


MAGIC = b"CNBLM001"
MAX_REDIS_BYTES = 512 * 1024 * 1024


def offsets(work_id, bits):
    digest = hashlib.sha256(work_id.encode("utf-8")).digest()
    first = int.from_bytes(digest[:4], "big") % bits
    step = 1 + int.from_bytes(digest[4:8], "big") % (bits - 1)
    return ((first + step * index) % bits for index in range(7))


def build(export_dir, snapshot_id, output):
    properties = dict(
        line.split("=", 1)
        for raw in (export_dir / "manifest.properties").read_text(encoding="utf-8").splitlines()
        if (line := raw.strip()) and not line.startswith(("#", "!"))
    )
    expected = int(properties["works"])
    revision = int(properties["revision"])
    size = max(1, (10 * expected + 7) // 8)
    if expected < 0 or revision < 0 or size + len(MAGIC) > MAX_REDIS_BYTES:
        raise ValueError("Export metadata falls outside the Redis bitmap limits")

    shards = sorted((export_dir / "works").glob("part-*.parquet"))
    if not shards:
        raise ValueError("Export is missing works Parquet shards")

    bitmap = bytearray(size)
    bits = 8 * size
    actual = 0
    for shard in shards:
        for batch in pq.ParquetFile(shard).iter_batches(columns=["id"]):
            for work_id in batch.column(0).to_pylist():
                if not isinstance(work_id, str) or not work_id:
                    raise ValueError("Export contains an invalid work ID")
                for bit in offsets(work_id, bits):
                    bitmap[bit // 8] |= 1 << (7 - bit % 8)
                actual += 1
    if actual != expected:
        raise ValueError("Export work count differs from the manifest")

    with tempfile.NamedTemporaryFile(prefix=".bloom-", dir=output.parent, delete=False) as handle:
        temporary = Path(handle.name)
        try:
            handle.write(MAGIC)
            handle.write(bitmap)
            handle.close()
            os.replace(temporary, output)
        finally:
            handle.close()
            temporary.unlink(missing_ok=True)
    return f"cn:query:kuzu:bloom:v1:{snapshot_id}:{revision}"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export_dir", type=Path)
    parser.add_argument("snapshot_id", type=UUID)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    print(build(args.export_dir, args.snapshot_id, args.output))


if __name__ == "__main__":
    main()
