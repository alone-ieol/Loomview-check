#!/usr/bin/env python3
"""Host-side payload server for LoomView verification.

Serves verification/payloads/*.html with __HOST__ substituted, and logs
every request as JSONL so beacons (fetch/img/script) are hard evidence.
Emulator reaches this host at 10.0.2.2.
"""
import argparse
import json
import ssl
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PAYLOADS = Path(__file__).parent / "payloads"
LOG_PATH = Path("results/server-requests.jsonl")


class Handler(BaseHTTPRequestHandler):
    def _log(self):
        LOG_PATH.parent.mkdir(parents=True, exist_ok=True)
        entry = {
            "ts": time.time(),
            "method": self.command,
            "path": self.path,
            "ua": self.headers.get("User-Agent", ""),
            "origin": self.headers.get("Origin", ""),
            "referer": self.headers.get("Referer", ""),
        }
        with LOG_PATH.open("a") as f:
            f.write(json.dumps(entry) + "\n")

    def do_GET(self):
        self._log()
        name = self.path.split("?")[0].lstrip("/") or "external.html"
        target = PAYLOADS / name
        if target.suffix in (".html", ".js", ".txt") and target.is_file():
            body = target.read_text().replace("__HOST__", self.headers.get("Host", ""))
            data = body.encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            self.wfile.write(data)
        elif name == "tone.wav":
            import io, math, struct, wave
            buf = io.BytesIO()
            with wave.open(buf, "wb") as w:
                w.setnchannels(1); w.setsampwidth(2); w.setframerate(8000)
                frames = b"".join(struct.pack("<h", int(8000 * math.sin(i / 8)))
                                   for i in range(8000 * 3))
                w.writeframes(frames)
            data = buf.getvalue()
            self.send_response(200)
            self.send_header("Content-Type", "audio/wav")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        elif name.startswith("beacon"):
            self.send_response(200)
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            self.wfile.write(b"ok")
        else:
            self.send_response(404)
            self.end_headers()

    def do_POST(self):
        # N-3: POST must be recorded too, or "nothing reached the server"
        # is vacuous for POST navigation probes.
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            self.rfile.read(length)
        self._log()
        self.send_response(200)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(b"ok")

    def log_message(self, *args):
        pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--cert", help="PEM cert+key for HTTPS (self-signed)")
    args = ap.parse_args()
    server = ThreadingHTTPServer(("0.0.0.0", args.port), Handler)
    if args.cert:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(args.cert)
        server.socket = ctx.wrap_socket(server.socket, server_side=True)
    print(f"serving on {args.port} https={bool(args.cert)}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
