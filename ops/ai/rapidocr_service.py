"""Lightweight CPU-only RapidOCR HTTP sidecar for CognitaNexus claim evidence review assistance."""

import argparse
import base64
from http.server import BaseHTTPRequestHandler, HTTPServer
import io
import json
import sys


def load_engine():
    try:
        from rapidocr_onnxruntime import RapidOCR
    except ImportError as exc:
        raise RuntimeError(
            "Install rapidocr-onnxruntime (and optional pypdf for PDF text) to run this sidecar"
        ) from exc
    return RapidOCR()


def extract_lines(engine, content_type: str, payload: bytes) -> list[dict]:
    if content_type == "application/pdf":
        try:
            from pypdf import PdfReader

            reader = PdfReader(io.BytesIO(payload))
            lines = []
            for page in reader.pages[:5]:
                for raw in (page.extract_text() or "").splitlines():
                    text = raw.strip()
                    if text:
                        lines.append({"text": text, "confidence": 1.0})
            if lines:
                return lines
        except ImportError:
            pass
    result, _ = engine(payload)
    if not result:
        return []
    return [
        {"text": str(item[1]).strip(), "confidence": float(item[2])}
        for item in result
        if len(item) >= 3 and str(item[1]).strip()
    ]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8091)
    args = parser.parse_args()
    engine = load_engine()

    class Handler(BaseHTTPRequestHandler):
        def _send_json(self, code: int, body: dict) -> None:
            raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):
            if self.path == "/health":
                self._send_json(200, {"status": "UP", "engine": "RapidOCR"})
                return
            self._send_json(404, {"error": "not found"})

        def do_POST(self):
            if self.path != "/ocr":
                self._send_json(404, {"error": "not found"})
                return
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0 or length > 16 * 1024 * 1024:
                self._send_json(400, {"error": "invalid payload size"})
                return
            try:
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                raw_bytes = base64.b64decode(body["contentBase64"], validate=True)
                lines = extract_lines(engine, body.get("contentType", ""), raw_bytes)
                self._send_json(200, {"lines": lines, "advisoryOnly": True})
            except Exception as exc:
                self._send_json(422, {"error": str(exc)})

        def log_message(self, fmt, *fmt_args):
            # Do not log request bodies or sensitive evidence details
            sys.stderr.write(f"[rapidocr] {self.command} {self.path}\n")

    server = HTTPServer((args.host, args.port), Handler)
    print(f"RapidOCR sidecar listening on http://{args.host}:{args.port}", flush=True)
    server.serve_forever()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
