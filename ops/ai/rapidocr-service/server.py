#!/usr/bin/env python3
"""
Lightweight CPU RapidOCR HTTP service matching core-service AiReviewAssistService contract.

Endpoints:
  GET  /health -> {"status": "UP", "engine": "rapidocr-onnxruntime"}
  POST /ocr    -> input: {"contentType": "image/png", "contentBase64": "..."}
                  output: {"lines": [{"text": "...", "confidence": 0.98}], "elapsedMs": 123}
"""

import base64
import io
import json
import os
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import numpy as np
from PIL import Image
from rapidocr_onnxruntime import RapidOCR

HOST = os.environ.get("OCR_HOST", "127.0.0.1")
PORT = int(os.environ.get("OCR_PORT", "8091"))
MAX_BYTES = int(os.environ.get("OCR_MAX_BYTES", str(12 * 1024 * 1024)))

ocr_engine = RapidOCR()


def decode_image(content_bytes: bytes, content_type: str) -> np.ndarray:
    ct = (content_type or "").lower()
    if "pdf" in ct or content_bytes[:4] == b"%PDF":
        try:
            import pypdfium2 as pdfium

            pdf = pdfium.PdfDocument(content_bytes)
            page = pdf[0]
            pil_image = page.render(scale=2.0).to_pil().convert("RGB")
            return np.array(pil_image)
        except Exception as exc:
            raise ValueError(f"PDF OCR requires pypdfium2 ({exc})") from exc
    image = Image.open(io.BytesIO(content_bytes)).convert("RGB")
    return np.array(image)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        print(f"[rapidocr] {self.address_string()} - {fmt % args}", flush=True)

    def _send_json(self, status: int, payload: dict):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/health":
            self._send_json(200, {"status": "UP", "engine": "rapidocr-onnxruntime"})
            return
        self._send_json(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/ocr":
            self._send_json(404, {"error": "not found"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0 or length > MAX_BYTES:
                self._send_json(400, {"error": "invalid payload size"})
                return
            req = json.loads(self.rfile.read(length).decode("utf-8"))
            raw_b64 = req.get("contentBase64") or ""
            content_type = req.get("contentType") or "image/png"
            raw_bytes = base64.b64decode(raw_b64)
            t0 = time.perf_counter()
            img_arr = decode_image(raw_bytes, content_type)
            result, _ = ocr_engine(img_arr)
            lines = []
            if result:
                for item in result:
                    # rapidocr_onnxruntime returns [box, text, score]
                    text = str(item[1]).strip() if len(item) > 1 else ""
                    conf = float(item[2]) if len(item) > 2 and item[2] is not None else 0.0
                    if text:
                        lines.append({"text": text, "confidence": round(conf, 4)})
            elapsed_ms = round((time.perf_counter() - t0) * 1000, 1)
            self._send_json(200, {"lines": lines, "elapsedMs": elapsed_ms})
        except Exception as exc:
            self._send_json(422, {"error": str(exc)})


if __name__ == "__main__":
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    print(f"[rapidocr] listening on http://{HOST}:{PORT}", flush=True)
    server.serve_forever()
