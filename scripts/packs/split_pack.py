#!/usr/bin/env python3
"""Splits a large file into < 2 GB parts + a manifest for PocketMind's pack installer.
usage: split_pack.py FILE NAME [--part-size BYTES] [--out DIR]
writes NAME.part1..N and NAME.manifest.json (SHA-256 of every part and of the whole file)."""
import argparse, hashlib, json, os
ap = argparse.ArgumentParser()
ap.add_argument("file"); ap.add_argument("name")
ap.add_argument("--part-size", type=int, default=1_900_000_000)
ap.add_argument("--out", default=".")
a = ap.parse_args()
whole, parts, i = hashlib.sha256(), [], 0
with open(a.file, "rb") as f:
    while True:
        i += 1
        name = f"{a.name}.part{i}"
        h, n = hashlib.sha256(), 0
        with open(os.path.join(a.out, name), "wb") as o:
            while n < a.part_size:
                chunk = f.read(min(1 << 24, a.part_size - n))
                if not chunk: break
                o.write(chunk); h.update(chunk); whole.update(chunk); n += len(chunk)
        if n == 0:
            os.remove(os.path.join(a.out, name)); break
        parts.append({"file": name, "size": n, "sha256": h.hexdigest()})
        if n < a.part_size: break
manifest = {"name": a.name, "file": os.path.basename(a.file), "size": os.path.getsize(a.file), "sha256": whole.hexdigest(), "parts": parts}
json.dump(manifest, open(os.path.join(a.out, f"{a.name}.manifest.json"), "w"), indent=1)
print(json.dumps(manifest, indent=1))
