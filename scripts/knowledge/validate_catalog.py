#!/usr/bin/env python3
"""Re-validates PocketMind Knowledge catalog entries (template kind) with a live request.

usage: validate_catalog.py [--catalog PATH] [--only id,id] [--sample N] [--write]
--write updates each checked entry's "verified" flag and "verified_at" date in the catalog.
Exit code 0 always (a report, not a gate); results printed as a table and written to
validation-report.json next to the catalog.
"""
import argparse, datetime, json, os, random, sys, urllib.parse, urllib.request

SAMPLES = {  # sample query per entry id (default: "water")
    "pubchem": "aspirin", "restcountries": "france", "zippopotam": "90210", "worldbank_gdp": "FR",
    "worldbank_pop": "JP", "frankfurter": "USD", "endoflife": "python", "bible": "john 3:16",
    "dictionaryapi": "serendipity", "poetrydb": "Ozymandias", "nhtsa_models": "honda", "nobel": "Curie",
    "wayback": "example.com", "thesportsdb_teams": "Arsenal", "thesportsdb_players": "Messi",
    "themealdb": "curry", "thecocktaildb": "margarita", "openfda_label": "ibuprofen",
    "openfda_food_recall": "listeria", "openfda_device_recall": "pump", "musicbrainz": "Radiohead",
    "musicbrainz_release": "OK Computer", "itunes": "Beatles", "tvmaze": "office", "datamuse": "happy",
}
UA = "PocketMind-catalog-validator/0.3 (+https://github.com/batjoe347-code/PocketMind)"

def path(obj, p):
    if p and "|" in p:  # alternatives: first non-empty wins
        for alt in p.split("|"):
            v = path(obj, alt)
            if v not in (None, "", []): return v
        return None
    if p in ("", None): return obj
    if p == ".": return obj
    for part in p.split("."):
        if isinstance(obj, list):
            try: obj = obj[int(part)]
            except (ValueError, IndexError): return None
        elif isinstance(obj, dict): obj = obj.get(part)
        else: return None
        if obj is None: return None
    return obj

def fill(t, q):
    now = datetime.date.today()
    return (t.replace("{q}", urllib.parse.quote(q)).replace("{lang}", "en")
             .replace("{MM}", f"{now.month:02d}").replace("{DD}", f"{now.day:02d}"))

def check(e):
    q = SAMPLES.get(e["id"], "water")
    url = fill(e["url"], q)
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "application/json", **e.get("headers", {})})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            data = json.loads(r.read().decode("utf-8", "replace"))
    except Exception as ex:
        return False, f"{type(ex).__name__}: {str(ex)[:80]}"
    items = path(data, e.get("items", ""))
    if isinstance(items, dict): items = [items]
    if not isinstance(items, list) or not items: return False, "no items at path " + repr(e.get("items"))
    t = path(items[0], e.get("title") or ".")
    if t in (None, "", []): return False, "empty title at " + repr(e.get("title"))
    return True, str(t)[:60]

def main():
    ap = argparse.ArgumentParser()
    here = os.path.dirname(os.path.abspath(__file__))
    ap.add_argument("--catalog", default=os.path.join(here, "../../app/src/main/assets/knowledge/catalog.json"))
    ap.add_argument("--only"); ap.add_argument("--sample", type=int); ap.add_argument("--write", action="store_true")
    a = ap.parse_args()
    cat = json.load(open(a.catalog))
    todo = [e for e in cat["entries"] if e.get("kind") == "template"]
    if a.only: todo = [e for e in todo if e["id"] in a.only.split(",")]
    if a.sample: random.seed(7); todo = random.sample(todo, min(a.sample, len(todo)))
    report, today = {}, datetime.date.today().isoformat()
    for e in todo:
        ok, msg = check(e)
        report[e["id"]] = {"ok": ok, "detail": msg}
        print(f"{'OK ' if ok else 'BAD'} {e['id']:<24} {msg}")
        if a.write:
            e["verified"] = ok
            e["verified_at"] = today
    json.dump(report, open(os.path.join(os.path.dirname(a.catalog), "validation-report.json"), "w"), indent=1)
    if a.write: json.dump(cat, open(a.catalog, "w"), indent=1, ensure_ascii=False)
    print(f"{sum(r['ok'] for r in report.values())}/{len(report)} ok")

if __name__ == "__main__":
    main()
