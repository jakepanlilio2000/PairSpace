#!/usr/bin/env python3
"""Tiny local tile server used to verify the app's configurable MapTileProvider.

Serves a generated 256x256 PNG for any /{z}/{x}/{y}.png request and logs each hit,
so the reconstruction's HTTP tile path can be exercised without internet access.
Bind on 0.0.0.0 so the Android emulator can reach it via 10.0.2.2.
"""
import io
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:
    from PIL import Image, ImageDraw
except ImportError:  # Pillow is bundled with the workspace Python
    print("Pillow is required", file=sys.stderr)
    raise

CACHE = {}


def tile_png(path: str) -> bytes:
    if path in CACHE:
        return CACHE[path]
    im = Image.new("RGB", (256, 256), (214, 232, 219))
    d = ImageDraw.Draw(im)
    d.rectangle([0, 0, 255, 255], outline=(120, 150, 128), width=4)
    d.line([(0, 0), (255, 255)], fill=(150, 180, 158), width=2)
    d.line([(255, 0), (0, 255)], fill=(150, 180, 158), width=2)
    d.text((16, 16), path, fill=(40, 60, 48))
    buf = io.BytesIO()
    im.save(buf, "PNG")
    data = buf.getvalue()
    CACHE[path] = data
    return data


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        data = tile_png(self.path)
        self.send_response(200)
        self.send_header("Content-Type", "image/png")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        print(f"tile {self.path} -> {len(data)} bytes", flush=True)

    def log_message(self, fmt, *args):
        pass


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8123
    server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    print(f"tile server on 0.0.0.0:{port}", flush=True)
    server.serve_forever()
