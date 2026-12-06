#!/usr/bin/env python3
"""
Lightweight CPU text-to-embedding HTTP service for KuzuSemanticSearchService (AD #3).

Supports:
  - EMBED_BACKEND=fastembed (default): fastembed ONNX BAAI/bge-small-en-v1.5 (384d, ~67 MB)
  - EMBED_BACKEND=ollama: proxies POST /embed to local Ollama /api/embed

Endpoints:
  GET  /health -> {"status": "UP", "backend": ..., "model": ..., "dimension": ...}
  POST /embed  -> input: {"text": "...", "model": "..."}
                  output: {"model": "...", "dimension": 384, "embedding": [...], "elapsedMs": 18.2}
"""

import json
import os
import socket
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

if os.environ.get("EMBED_IPV4_ONLY", "").strip().lower() in ("1", "true", "yes"):
    _orig_getaddrinfo = socket.getaddrinfo

    def _ipv4_getaddrinfo(host, port, family=0, type=0, proto=0, flags=0):
        return _orig_getaddrinfo(host, port, socket.AF_INET, type, proto, flags)

    socket.getaddrinfo = _ipv4_getaddrinfo

HOST = os.environ.get("EMBED_HOST", "127.0.0.1")
PORT = int(os.environ.get("EMBED_PORT", "8092"))
BACKEND = os.environ.get("EMBED_BACKEND", "fastembed").strip().lower()
MODEL = os.environ.get("EMBED_MODEL", "BAAI/bge-small-en-v1.5").strip()
OLLAMA_URL = os.environ.get("OLLAMA_URL", "http://127.0.0.1:11434").rstrip("/")

_embedder = None
_dim = None


def init_backend():
    global _embedder, _dim
    if BACKEND == "fastembed":
        from fastembed import TextEmbedding

        _embedder = TextEmbedding(model_name=MODEL)
        sample = next(_embedder.embed(["warmup"]))
        _dim = len(sample)
        print(f"[embed] loaded fastembed model={MODEL} dim={_dim}", flush=True)
    elif BACKEND == "ollama":
        print(f"[embed] proxying to ollama={OLLAMA_URL} model={MODEL}", flush=True)
    else:
        raise RuntimeError(f"Unsupported EMBED_BACKEND={BACKEND}")


def encode_text(text: str, requested_model: str) -> list[float]:
    if BACKEND == "fastembed":
        vec = next(_embedder.embed([text]))
        return [float(x) for x in vec.tolist()]
    req_data = json.dumps({"model": requested_model or MODEL, "input": text}).encode("utf-8")
    req = urllib.request.Request(
        f"{OLLAMA_URL}/api/embed",
        data=req_data,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=15) as resp:
        body = json.loads(resp.read().decode("utf-8"))
        embs = body.get("embeddings") or []
        if not embs:
            raise RuntimeError("Empty embeddings from Ollama")
        return [float(x) for x in embs[0]]


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        print(f"[embed] {self.address_string()} - {fmt % args}", flush=True)

    def _send_json(self, status: int, payload: dict):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/health":
            self._send_json(
                200,
                {"status": "UP", "backend": BACKEND, "model": MODEL, "dimension": _dim},
            )
            return
        self._send_json(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/embed":
            self._send_json(404, {"error": "not found"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0 or length > 65536:
                self._send_json(400, {"error": "invalid payload size"})
                return
            req = json.loads(self.rfile.read(length).decode("utf-8"))
            text = str(req.get("text") or req.get("input") or "").strip()
            if not text:
                self._send_json(400, {"error": "text is required"})
                return
            t0 = time.perf_counter()
            vec = encode_text(text, str(req.get("model") or MODEL))
            elapsed_ms = round((time.perf_counter() - t0) * 1000, 1)
            self._send_json(
                200,
                {
                    "model": MODEL,
                    "dimension": len(vec),
                    "embedding": vec,
                    "elapsedMs": elapsed_ms,
                },
            )
        except Exception as exc:
            self._send_json(503, {"error": str(exc)})


if __name__ == "__main__":
    init_backend()
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    print(f"[embed] listening on http://{HOST}:{PORT}", flush=True)
    server.serve_forever()
