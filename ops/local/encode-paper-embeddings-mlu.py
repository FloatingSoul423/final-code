"""Offline paper embedding generator for Cambricon MLU370 (torch_mlu), CUDA, or CPU.

Zero extra pip dependencies beyond standard offline PyTorch images:
  requires only torch (+ optional torch_mlu), transformers, pyarrow, numpy.

Input:
  Directory of part-*.parquet (or single .parquet file) containing:
    id (string), title (string), optional abstract_text (string)

Output:
  KuzuSnapshotBuilder-compatible embeddings/part-*.parquet shards with exact schema:
    id: string
    embedding: fixed_size_list<item: float32>[dim]  (maps directly to Kuzu FLOAT[dim])
  plus embedding_manifest.json and manifest.properties snippet.

Recommended multi-card launch on 2*MLU370-X4 (avoids fork/CNRT context conflicts):
  MLU_VISIBLE_DEVICES=0 python3 encode-paper-embeddings-mlu.py \
      --input /data/top2m --model-dir /data/bge-small-en-v1.5 \
      --model-name BAAI/bge-small-en-v1.5 --output-dir /data/embeddings \
      --device mlu:0 --shard-index 0 --num-shards 2 --resume &
  MLU_VISIBLE_DEVICES=1 python3 encode-paper-embeddings-mlu.py \
      --input /data/top2m --model-dir /data/bge-small-en-v1.5 \
      --model-name BAAI/bge-small-en-v1.5 --output-dir /data/embeddings \
      --device mlu:0 --shard-index 1 --num-shards 2 --resume &
  wait
  python3 encode-paper-embeddings-mlu.py --finalize-only \
      --output-dir /data/embeddings --model-name BAAI/bge-small-en-v1.5
"""

import argparse
from contextlib import nullcontext
from datetime import datetime, timezone
import json
import math
import os
from pathlib import Path
import time

import numpy as np
import pyarrow as pa
import pyarrow.parquet as pq
import torch
import torch.nn.functional as F
from transformers import AutoModel, AutoTokenizer

try:
    import torch_mlu  # noqa: F401
except Exception:
    torch_mlu = None


def resolve_device(spec: str) -> torch.device:
    if spec != "auto":
        return torch.device(spec)
    if hasattr(torch, "mlu") and torch.mlu.is_available():
        return torch.device("mlu:0")
    if torch.cuda.is_available():
        return torch.device("cuda:0")
    return torch.device("cpu")


def list_input_files(input_path: Path) -> list[Path]:
    if input_path.is_file():
        return [input_path]
    files = sorted(p for p in input_path.glob("*.parquet") if p.is_file())
    if not files:
        raise FileNotFoundError(f"No .parquet files found in {input_path}")
    return files


def build_text(title: str | None, abstract_text: str | None, max_chars: int, prefix: str) -> str:
    t = (title or "").strip()
    a = (abstract_text or "").strip()
    body = f"{t}\n{a}" if a else t
    if prefix:
        body = prefix + body
    return body[:max_chars] if len(body) > max_chars else body


def pool_hidden(last_hidden: torch.Tensor, attention_mask: torch.Tensor, mode: str) -> torch.Tensor:
    if mode == "cls":
        return last_hidden[:, 0]
    mask = attention_mask.unsqueeze(-1).type_as(last_hidden)
    summed = (last_hidden * mask).sum(dim=1)
    denom = mask.sum(dim=1).clamp(min=1e-9)
    return summed / denom


def make_autocast(device: torch.device, use_fp16: bool):
    if not use_fp16 or device.type not in ("mlu", "cuda"):
        return nullcontext()
    if device.type == "mlu" and hasattr(torch, "mlu") and hasattr(torch.mlu, "amp"):
        return torch.mlu.amp.autocast(dtype=torch.float16)
    return torch.amp.autocast(device_type=device.type, dtype=torch.float16)


@torch.inference_mode()
def encode_chunk(
    model: AutoModel,
    tokenizer: AutoTokenizer,
    texts: list[str],
    device: torch.device,
    batch_size: int,
    max_length: int,
    pooling: str,
    use_fp16: bool,
) -> np.ndarray:
    n = len(texts)
    if n == 0:
        return np.empty((0, 0), dtype=np.float32)

    # Sort by character length to minimize padding waste (2-3x faster on variable-length abstracts)
    order = sorted(range(n), key=lambda i: len(texts[i]))
    sorted_texts = [texts[i] for i in order]
    out_batches: list[np.ndarray] = []

    for start in range(0, n, batch_size):
        batch = sorted_texts[start : start + batch_size]
        enc = tokenizer(
            batch,
            padding=True,
            truncation=True,
            max_length=max_length,
            return_tensors="pt",
        )
        enc = {k: v.to(device, non_blocking=True) for k, v in enc.items()}
        with make_autocast(device, use_fp16):
            outputs = model(**enc)
            emb = pool_hidden(outputs.last_hidden_state, enc["attention_mask"], pooling)
            emb = F.normalize(emb.float(), p=2, dim=-1)
        out_batches.append(emb.cpu().numpy().astype(np.float32, copy=False))

    sorted_mat = np.concatenate(out_batches, axis=0)
    # Restore original row order
    restored = np.empty_like(sorted_mat)
    restored[order] = sorted_mat
    return restored


def write_embedding_shard(out_file: Path, ids: list[str], vectors: np.ndarray) -> int:
    if vectors.ndim != 2 or vectors.shape[0] != len(ids):
        raise ValueError(f"Vector shape mismatch: ids={len(ids)} vs vectors={vectors.shape}")
    dim = int(vectors.shape[1])

    # Guard against NaN/Inf/zero-norm vectors rejected by KuzuVectorIndex.isValidVector
    norms = np.linalg.norm(vectors, axis=1)
    valid_mask = np.isfinite(vectors).all(axis=1) & (norms >= 1e-6)
    if not valid_mask.all():
        dropped = int((~valid_mask).sum())
        print(f"[encode] WARN dropped {dropped} non-finite/zero-norm vectors in {out_file.name}", flush=True)
        ids = [i for i, ok in zip(ids, valid_mask) if ok]
        vectors = vectors[valid_mask]

    flat = np.ascontiguousarray(vectors, dtype=np.float32).reshape(-1)
    emb_array = pa.FixedSizeListArray.from_arrays(pa.array(flat, type=pa.float32()), dim)
    table = pa.table(
        {"id": pa.array(ids, type=pa.string()), "embedding": emb_array},
        schema=pa.schema([("id", pa.string()), ("embedding", pa.list_(pa.float32(), dim))]),
    )
    tmp_file = out_file.with_suffix(".parquet.tmp")
    pq.write_table(table, tmp_file, compression="zstd")
    tmp_file.rename(out_file)
    return len(ids)


def finalize_output(output_dir: Path, model_name: str) -> int:
    # Rename worker shards (worker-*-chunk-*.parquet) cleanly to part-00000.parquet ...
    worker_files = sorted(output_dir.glob("worker-*.parquet"))
    existing_parts = sorted(output_dir.glob("part-*.parquet"))
    if worker_files:
        for old in existing_parts:
            old.unlink()
        for idx, wf in enumerate(worker_files):
            wf.rename(output_dir / f"part-{idx:05d}.parquet")

    parts = sorted(output_dir.glob("part-*.parquet"))
    if not parts:
        raise FileNotFoundError(f"No parquet shards found in {output_dir}")

    total_rows = 0
    total_bytes = 0
    dim = None
    for p in parts:
        pf = pq.ParquetFile(p)
        total_rows += pf.metadata.num_rows
        total_bytes += p.stat().st_size
        field = pf.schema_arrow.field("embedding")
        cur_dim = field.type.list_size
        if dim is None:
            dim = cur_dim
        elif dim != cur_dim:
            raise ValueError(f"Inconsistent embedding dimension in {p}: {cur_dim} != {dim}")

    snippet = (
        f"embedding_model={model_name}\n"
        f"embedding_dimension={dim}\n"
        f"embeddings={total_rows}\n"
    )
    (output_dir / "manifest_embedding_lines.properties").write_text(snippet, encoding="utf-8")
    summary = {
        "createdAt": datetime.now(timezone.utc).isoformat(),
        "model": model_name,
        "dimension": dim,
        "embeddings": total_rows,
        "shards": len(parts),
        "totalSizeBytes": total_bytes,
        "totalSizeGB": round(total_bytes / (1024 ** 3), 4),
    }
    (output_dir / "embedding_manifest.json").write_text(
        json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )
    print("=== Finalized Kuzu Embeddings ===", flush=True)
    print(json.dumps(summary, indent=2, ensure_ascii=False), flush=True)
    print("=== Append these lines to Kuzu manifest.properties ===", flush=True)
    print(snippet.strip(), flush=True)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", type=Path, help="Input Parquet file or directory")
    parser.add_argument("--model-dir", type=Path, help="Local HuggingFace model directory (offline)")
    parser.add_argument(
        "--model-name",
        default="BAAI/bge-small-en-v1.5",
        help="Logical model identifier recorded in Kuzu EmbeddingMeta",
    )
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--device", default="auto", help="auto | mlu:0 | cuda:0 | cpu")
    parser.add_argument("--pooling", choices=["cls", "mean"], default="cls")
    parser.add_argument("--text-prefix", default="", help="Optional prefix (e.g. 'passage: ' for e5)")
    parser.add_argument("--batch-size", type=int, default=256)
    parser.add_argument("--chunk-rows", type=int, default=50_000)
    parser.add_argument("--max-length", type=int, default=256)
    parser.add_argument("--max-chars", type=int, default=2000)
    parser.add_argument("--fp32", action="store_true", help="Disable FP16 autocast")
    parser.add_argument("--shard-index", type=int, default=0, help="Worker rank [0..num-shards-1]")
    parser.add_argument("--num-shards", type=int, default=1, help="Total parallel workers")
    parser.add_argument("--resume", action="store_true", help="Skip already written chunks")
    parser.add_argument("--finalize-only", action="store_true", help="Rename worker shards & write manifest")
    args = parser.parse_args()

    out_dir = args.output_dir.expanduser().resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    if args.finalize_only:
        return finalize_output(out_dir, args.model_name)

    if args.input is None or args.model_dir is None:
        raise SystemExit("--input and --model-dir are required unless --finalize-only is set")
    if not (0 <= args.shard_index < args.num_shards):
        raise SystemExit("--shard-index must satisfy 0 <= shard-index < num-shards")

    os.environ.setdefault("TOKENIZERS_PARALLELISM", "true")
    device = resolve_device(args.device)
    model_dir = args.model_dir.expanduser().resolve()
    input_files = list_input_files(args.input.expanduser().resolve())

    t0 = time.monotonic()
    print(
        f"[encode rank={args.shard_index}/{args.num_shards}] device={device} "
        f"fp16={not args.fp32} batch={args.batch_size} max_len={args.max_length} "
        f"model={model_dir} files={len(input_files)}",
        flush=True,
    )

    tokenizer = AutoTokenizer.from_pretrained(str(model_dir), local_files_only=True)
    model = AutoModel.from_pretrained(str(model_dir), local_files_only=True)
    model.eval().to(device)

    # Stream input Parquet in fixed chunk_rows blocks and assign chunk_id % num_shards == shard_index
    chunk_id = 0
    written_total = 0
    processed_chunks = 0
    buf_ids: list[str] = []
    buf_texts: list[str] = []

    def flush_chunk(cid: int, ids: list[str], texts: list[str]) -> None:
        nonlocal written_total, processed_chunks
        if cid % args.num_shards != args.shard_index:
            return
        out_file = out_dir / f"worker-{args.shard_index:02d}-chunk-{cid:06d}.parquet"
        if args.resume and out_file.is_file() and out_file.stat().st_size > 0:
            pf = pq.ParquetFile(out_file)
            written_total += pf.metadata.num_rows
            processed_chunks += 1
            print(
                f"[encode rank={args.shard_index}] skipped existing {out_file.name} "
                f"(rows={pf.metadata.num_rows:,})",
                flush=True,
            )
            return
        tc = time.monotonic()
        vecs = encode_chunk(
            model=model,
            tokenizer=tokenizer,
            texts=texts,
            device=device,
            batch_size=args.batch_size,
            max_length=args.max_length,
            pooling=args.pooling,
            use_fp16=not args.fp32,
        )
        n_ok = write_embedding_shard(out_file, ids, vecs)
        written_total += n_ok
        processed_chunks += 1
        dt = time.monotonic() - tc
        rate = n_ok / max(dt, 1e-6)
        overall_rate = written_total / max(time.monotonic() - t0, 1e-6)
        print(
            f"[encode rank={args.shard_index}] wrote {out_file.name} rows={n_ok:,} dim={vecs.shape[1]} "
            f"chunk={dt:.1f}s ({rate:,.0f} docs/s) total={written_total:,} avg={overall_rate:,.0f} docs/s",
            flush=True,
        )

    for path in input_files:
        pf = pq.ParquetFile(path)
        cols = [c for c in ("id", "title", "abstract_text") if c in pf.schema_arrow.names]
        if "id" not in cols or "title" not in cols:
            raise ValueError(f"{path} must contain at least 'id' and 'title' columns")
        has_abs = "abstract_text" in cols

        for rb in pf.iter_batches(batch_size=min(args.chunk_rows, 32_768), columns=cols):
            id_col = rb.column("id").to_pylist()
            title_col = rb.column("title").to_pylist()
            abs_col = rb.column("abstract_text").to_pylist() if has_abs else [None] * len(id_col)

            for wid, title, abst in zip(id_col, title_col, abs_col):
                if not wid or not title:
                    continue
                buf_ids.append(wid)
                buf_texts.append(build_text(title, abst, args.max_chars, args.text_prefix))
                if len(buf_ids) >= args.chunk_rows:
                    flush_chunk(chunk_id, buf_ids, buf_texts)
                    chunk_id += 1
                    buf_ids = []
                    buf_texts = []

    if buf_ids:
        flush_chunk(chunk_id, buf_ids, buf_texts)

    print(
        f"[encode rank={args.shard_index}] DONE chunks={processed_chunks} "
        f"rows={written_total:,} elapsed={time.monotonic() - t0:.1f}s",
        flush=True,
    )
    if args.num_shards == 1:
        finalize_output(out_dir, args.model_name)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
