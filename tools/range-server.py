"""Один файл по http с докачкой (Range), как у видеосайтов: python3 range-server.py файл"""
import re, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
data = open(sys.argv[1], "rb").read()
class H(BaseHTTPRequestHandler):
    def do_GET(self):
        m = re.match(r"bytes=(\d+)-(\d*)", self.headers.get("Range", "")); a = int(m[1]) if m else 0; b = int(m[2]) if m and m[2] else len(data) - 1
        self.send_response(206 if m else 200); self.send_header("Content-Type", "video/mp4"); self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(b - a + 1))
        if m: self.send_header("Content-Range", f"bytes {a}-{b}/{len(data)}")
        self.end_headers()
        try: self.wfile.write(data[a:b + 1])
        except OSError: pass
ThreadingHTTPServer(("", 8123), H).serve_forever()
