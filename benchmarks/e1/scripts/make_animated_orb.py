#!/usr/bin/env python3
"""Draws the e1 demo's animated orb (R.raw.animated_orb): a 64x64 disc whose four quadrants take
turns lighting up, four frames, so the demo's image is ours by construction. Needs only Python and
Google's img2webp (libwebp: `brew install webp`).

Run from the repository root: python3 benchmarks/e1/scripts/make_animated_orb.py
"""
import math, os, struct, subprocess, tempfile, zlib

SIZE = 64
# Indigo, rose, teal, amber: one lit quadrant per frame over a soft version of all four.
COLORS = [(0x4F, 0x46, 0xE5), (0xE1, 0x1D, 0x48), (0x0D, 0x94, 0x88), (0xD9, 0x77, 0x06)]

def soft(c):
    return tuple(int(v * 0.35 + 255 * 0.65) for v in c)

def png(path, pixels):
    raw = b"".join(b"\x00" + bytes(v for px in row for v in px) for row in pixels)
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)
    with open(path, "wb") as f:
        f.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", SIZE, SIZE, 8, 6, 0, 0, 0))
                + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b""))

def frame(lit):
    c = (SIZE - 1) / 2
    rows = []
    for y in range(SIZE):
        row = []
        for x in range(SIZE):
            dx, dy = x - c, y - c
            r = math.hypot(dx, dy)
            if r > c:
                row.append((0, 0, 0, 0))
                continue
            quad = (0 if dx >= 0 else 1) if dy < 0 else (3 if dx >= 0 else 2)
            color = COLORS[lit] if (quad == lit or r < SIZE * 0.18) else soft(COLORS[quad])
            row.append(color + (255,))
        rows.append(row)
    return rows

def main():
    out = os.path.join("benchmarks", "e1", "src", "main", "res", "raw", "animated_orb.webp")
    with tempfile.TemporaryDirectory() as tmp:
        frames = []
        for i in range(4):
            p = os.path.join(tmp, f"f{i}.png")
            png(p, frame(i))
            frames.append(p)
        subprocess.run(["img2webp", "-loop", "0", "-lossless", "-d", "250", *frames, "-o", out], check=True)
    print("wrote", out)

if __name__ == "__main__":
    main()
