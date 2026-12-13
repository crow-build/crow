#!/usr/bin/env python3
"""Offline Pokédex data for a fair Views / Compose / Crow comparison.

Serves the same endpoints as the AndroidX hero benchmark's mock server
(compose/integration-tests/hero/pokedex/pokedex-macrobenchmark, `PokedexMockWebServer`),
so the network never decides which app has images to draw:

  GET /api/v2/pokemon?limit=N&offset=M   list page: {"count", "next", "previous", "results": [{"name"}]}
  GET /api/v2/pokemon/<name>             details: id, height, weight, base_experience, types, stats
  GET /api/v2/pokemon/<name>/image       a 300 x 300 radial-gradient PNG

The names (fake-names.txt) and the gradient palettes come from that AndroidX source (Apache-2.0,
see NOTICE). Images are generated once into a cache directory and then served from disk, as the
AndroidX server serves pregenerated files. Every app gets byte-identical responses.

Usage: mock_server.py [--port 8907] [--images <dir>]
Then: adb reverse tcp:8907 tcp:8907, and launch each app with apiUrl http://127.0.0.1:8907/api/v2/.
"""

import argparse
import json
import math
import random
import re
import struct
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

HERE = Path(__file__).resolve().parent
NAMES = [n for n in (HERE / "fake-names.txt").read_text().split("\n") if n]
BY_LOWER = {n.lower(): n for n in NAMES}

FIRST_PALETTE = [0xFFE2EFDE, 0xFFAFD0BF, 0xFF808F87, 0xFF9B7E46, 0xFFF4B266]
SECOND_PALETTE = [0xFFDCE0D9, 0xFF31081F, 0xFF6B0F1A, 0xFF595959, 0xFF808F85]
TYPES = ["A slow one", "A fast one", "A big one", "An adorable one", "A tiny one"]
STATS = ["hp", "attack", "speed", "defense"]


def java_hash(s: str) -> int:
    """String.hashCode() as a signed 32-bit int."""
    h = 0
    for ch in s:
        h = (31 * h + ord(ch)) & 0xFFFFFFFF
    return h - (1 << 32) if h >= 1 << 31 else h


def int32(v: int) -> int:
    v &= 0xFFFFFFFF
    return v - (1 << 32) if v >= 1 << 31 else v


def gradient_colors(name: str) -> tuple[int, int]:
    """AndroidX GradientColorsFor(name.hashCode() * 100)."""
    h = int32(java_hash(name) * 100)
    palette = FIRST_PALETTE if h & 1 else SECOND_PALETTE
    h >>= 1
    c1 = palette[h % 5]
    h >>= 8
    c2 = palette[h % 5]
    return c1, c2


def png(name: str, size: int = 300) -> bytes:
    c1, c2 = gradient_colors(name)
    a = [(c1 >> s) & 0xFF for s in (16, 8, 0)]
    b = [(c2 >> s) & 0xFF for s in (16, 8, 0)]
    c = size / 2
    r = math.hypot(c, c)
    rows = []
    for y in range(size):
        row = bytearray([0])
        dy = y + 0.5 - c
        for x in range(size):
            t = min(1.0, math.hypot(x + 0.5 - c, dy) / r)
            row += bytes(round(a[i] + (b[i] - a[i]) * t) for i in range(3))
        rows.append(bytes(row))

    def chunk(kind: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    header = struct.pack(">IIBBBBB", size, size, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", header)
        + chunk(b"IDAT", zlib.compress(b"".join(rows), 6))
        + chunk(b"IEND", b"")
    )


def info(name: str) -> dict:
    rnd = random.Random(java_hash(name))
    stats = []
    for stat in STATS:
        stats.append({"base_stat": rnd.randint(10, 300), "effort": 0, "stat": {"name": stat}})
    return {
        "id": NAMES.index(name) + 1,
        "name": name,
        "height": rnd.randint(10, 49),
        "weight": rnd.randint(80, 299),
        "base_experience": rnd.randint(0, 99),
        "types": [{"slot": 0, "type": {"name": rnd.choice(TYPES)}}],
        "stats": stats,
        "exp": rnd.randint(0, 999),
    }


class Handler(BaseHTTPRequestHandler):
    images: Path

    def log_message(self, *args) -> None:  # quiet: one line per request floods the terminal
        pass

    def send(self, body: bytes, kind: str) -> None:
        self.send_response(200)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:
        url = urlsplit(self.path)
        path = url.path.rstrip("/")
        if path == "/api/v2/pokemon":
            q = parse_qs(url.query)
            limit = int(q.get("limit", ["20"])[0])
            offset = int(q.get("offset", ["0"])[0])
            page = NAMES[max(0, offset) : max(0, offset) + limit]
            body = {"count": len(NAMES), "next": None, "previous": None,
                    "results": [{"name": n} for n in page]}
            return self.send(json.dumps(body).encode(), "application/json")
        m = re.fullmatch(r"/api/v2/pokemon/([^/]+)(/image)?", path)
        name = BY_LOWER.get(m.group(1).lower()) if m else None
        if name is None:
            self.send_error(404)
            return
        if m.group(2):
            file = self.images / f"{name}.png"
            if not file.exists():
                file.write_bytes(png(name))
            return self.send(file.read_bytes(), "image/png")
        return self.send(json.dumps(info(name)).encode(), "application/json")


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, default=8907)
    p.add_argument("--images", type=Path, default=HERE / "build" / "mock-images")
    p.add_argument("--pregenerate", action="store_true", help="write every image, then exit")
    args = p.parse_args()
    args.images.mkdir(parents=True, exist_ok=True)
    if args.pregenerate:
        for n in NAMES:
            f = args.images / f"{n}.png"
            if not f.exists():
                f.write_bytes(png(n))
        print(f"{len(NAMES)} images in {args.images}")
        return
    Handler.images = args.images
    print(f"serving {len(NAMES)} fake Pokemon on 127.0.0.1:{args.port}", flush=True)
    ThreadingHTTPServer(("127.0.0.1", args.port), Handler).serve_forever()


if __name__ == "__main__":
    main()
