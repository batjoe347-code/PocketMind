#!/usr/bin/env python3
"""Builds app/src/main/assets/knowledge/catalog.json: curated queryable entries (curated.py) plus
reference-only entries seeded from github.com/public-apis/public-apis (Auth: No, HTTPS: Yes, in
knowledge-relevant categories). Reference entries have no URL template: knowledge_search can only
point to them (name, description, homepage); they are marked unverified.
usage: build_catalog.py [public-apis README.md path]"""
import json, os, re, sys, datetime
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from curated import E

KEEP = {"Animals","Anime","Art & Design","Books","Business","Calendar","Currency Exchange","Dictionaries","Entertainment",
        "Environment","Finance","Food & Drink","Geocoding","Government","Health","Jobs","Music","News","Open Data",
        "Open Source Projects","Patent","Science & Math","Security","Sports & Fitness","Transportation","Vehicle","Video","Weather"}
here = os.path.dirname(os.path.abspath(__file__))
out = os.path.join(here, "../../app/src/main/assets/knowledge/catalog.json")
entries = [dict(x) for x in E]
seen = {x["id"] for x in entries}
readme = sys.argv[1] if len(sys.argv) > 1 else None
if readme:
    cat = None
    for line in open(readme, encoding="utf-8"):
        m = re.match(r"^### (.+)", line)
        if m: cat = m.group(1).strip(); continue
        if not line.startswith("| [") or cat not in KEEP: continue
        cols = [c.strip() for c in line.strip().strip("|").split("|")]
        nm = re.match(r"\[(.+?)\]\((.+?)\)", cols[0]) if cols else None
        if not nm or len(cols) < 5 or cols[2] not in ("No", "") or cols[3] != "Yes": continue
        rid = "ref_" + re.sub(r"[^a-z0-9]+", "_", nm.group(1).lower()).strip("_")
        if rid in seen: continue
        seen.add(rid)
        entries.append(dict(id=rid, name=nm.group(1), kind="reference", topics=[cat.lower()] + re.findall(r"[a-z]{4,}", cols[1].lower())[:6],
                            description=cols[1], homepage=nm.group(2), license="see provider (public-apis listing: Auth No, HTTPS Yes)",
                            verified=False))
os.makedirs(os.path.dirname(out), exist_ok=True)
json.dump({"version": 1, "built": datetime.date.today().isoformat(),
           "note": "PocketMind Knowledge catalog. kind=builtin: Kotlin source; template: generic JSON API; reference: pointer only.",
           "entries": entries}, open(out, "w"), indent=1, ensure_ascii=False)
print(len(entries), "entries ->", out)
