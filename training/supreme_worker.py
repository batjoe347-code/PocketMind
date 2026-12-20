"""Streams ONE registry source to its part file, in its own fresh Python process.

Started by supreme_lib.stream_all() with `python supreme_worker.py <args.json>`. A fresh process (not a fork of the
notebook kernel, whose threads can deadlock a forked child) means every byte it used goes back to the system when it
exits, so free Colab's RAM stays bounded however big a dataset's row groups are.
"""
import json, os, random, sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import supreme_lib as L  # noqa: E402


def load_tool_helpers(repo_dir):
    """apigen / hermes rows need the Mega Textbook's tool-format helpers; rebuild them from that notebook."""
    nb = json.load(open(os.path.join(repo_dir, "training", "PocketMind_Mega_Textbook_Colab.ipynb"), encoding="utf-8"))
    code = ["".join(c["source"]) for c in nb["cells"] if c["cell_type"] == "code"]
    cell = lambda marker: next(s for s in code if marker in s)
    g = {"os": os, "json": json, "random": random, "SEED": 3407, "PM_TARGET": 1400, "__name__": "pm_helpers"}
    cwd = os.getcwd()
    os.chdir(os.path.dirname(repo_dir))          # the cells expect ./PocketMind/...
    try:
        exec(cell("def parse_tools"), g)
        exec(cell("rng = random.Random(SEED)\npm = []"), g)
        exec(cell("def g_opencode"), g)
    finally:
        os.chdir(cwd)
    L.TOOL_HELPERS.update({k: g[k] for k in ("definition", "tool_block", "call", "calls", "xml_args", "schema_type", "hermes_convert")})


def main():
    a = json.load(open(sys.argv[1], encoding="utf-8"))
    e = a["entry"]
    if e.get("format") in ("apigen", "hermes"):
        load_tool_helpers(os.path.dirname(HERE))
    L._child(e, a["n"], a["part"], a["kw"])


if __name__ == "__main__":
    main()
