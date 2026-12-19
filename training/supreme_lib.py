"""PocketMind Supreme Brain / Mega Brain tracks: shared data pipeline.

Used by the Colab notebooks in this folder (they clone the repo, then `import supreme_lib`).
Nothing here trains a model; it streams open datasets listed in supreme_sources.json, converts every
row to chat messages, cleans, de-duplicates (exact + MinHash near-duplicates), balances topics and
mixes in PocketMind's own rows (identity, tools, and fast info-gathering drills over every source in
app/src/main/assets/knowledge/catalog.json).
"""
import hashlib, json, random, re, time, os, threading
from collections import Counter, defaultdict

TRACKS = {
    1: ("science", "Science, medicine & health"),
    2: ("humanities", "History, geography, humanities & languages"),
    3: ("law_business", "Law, government, business & economics"),
    4: ("creative", "Creative: game design, art, music, writing & sound"),
    5: ("everyday", "Everyday life, practical skills & general reasoning"),
}

# ---------------------------------------------------------------- helpers
THINK = re.compile(r"<think>.*?</think>\s*|<\|begin_of_thought\|>.*?<\|end_of_thought\|>\s*", re.S)
SOL = re.compile(r"<\|begin_of_solution\|>\s*(.*?)\s*<\|end_of_solution\|>", re.S)


def strip_think(s):
    """enable_thinking=False training: drop reasoning traces, keep the final answer."""
    s = str(s or "")
    m = SOL.search(s)
    if m:
        s = m.group(1)
    s = THINK.sub("", s)
    if "<think>" in s:  # unterminated trace
        return ""
    return s.strip()


def _msgs_from_roles(items, role_key="role", content_key="content"):
    out = []
    for m in items or []:
        if not isinstance(m, dict):
            continue
        role = str(m.get(role_key, "")).lower()
        text = m.get(content_key)
        if text is None:
            continue
        role = {"human": "user", "user": "user", "gpt": "assistant", "assistant": "assistant", "bot": "assistant", "model": "assistant",
                "chatgpt": "assistant", "system": "system", "tool": "user", "function": "user", "observation": "user",
                "function_response": "user", "ipython": "user"}.get(role)
        if not role:
            continue
        text = str(text)
        if role == "assistant":
            text = strip_think(text)
        if out and out[-1]["role"] == role and role != "system":
            out[-1]["content"] += "\n\n" + text
        else:
            out.append({"role": role, "content": text})
    # must alternate after an optional system turn and end with the assistant
    if out and out[0]["role"] == "system" and (not out[0]["content"].strip() or re.search(r"(?i)long thinking|begin_of_thought|<think>|step-by-step thinking process", out[0]["content"])):
        out = out[1:]  # reasoning traces are stripped, so drop prompts that ask for them
    while out and out[-1]["role"] != "assistant":
        out.pop()
    body = out[1:] if out and out[0]["role"] == "system" else out
    if not body or body[0]["role"] != "user":
        return None
    return out


def _pair(user, assistant, system=None):
    user, assistant = str(user or "").strip(), strip_think(assistant)
    if not user or not assistant:
        return None
    m = [{"role": "system", "content": str(system).strip()}] if system and str(system).strip() else []
    return m + [{"role": "user", "content": user}, {"role": "assistant", "content": assistant}]


def _passes(row, f):
    for k, allowed in (f.get("where") or {}).items():
        if str(row.get(k)) not in allowed:
            return False
    for k, lo in (f.get("min") or {}).items():
        try:
            if float(row.get(k) or 0) < lo:
                return False
        except Exception:
            return False
    for k, lo in (f.get("min_float") or {}).items():
        try:
            if float(row.get(k) or 0) < lo:
                return False
        except Exception:
            return False
    return True


LET = "ABCDEFGHIJ"


def _mc(question, choices, ans_idx, expl=None, ctx=None):
    if ans_idx is None or ans_idx < 0 or ans_idx >= len(choices):
        return None
    q = (ctx.strip() + "\n\n" if ctx else "") + str(question).strip() + "\n" + "\n".join(f"{LET[i]}) {c}" for i, c in enumerate(choices))
    a = f"**{LET[ans_idx]}) {choices[ans_idx]}**"
    if expl and str(expl).strip():
        a += "\n\n" + str(expl).strip()
    return _pair(q, a)


def conv_mc(r, f):
    q = r.get("question")
    ch, ans, expl = None, None, r.get("exp") or r.get("combinedfact")
    if "opa" in r:
        ch = [r.get(k) for k in ("opa", "opb", "opc", "opd")]
        ans = r.get("cop")
        ans = int(ans) if str(ans).isdigit() else None
    elif isinstance(r.get("options"), dict):
        keys = sorted(r["options"])
        ch = [r["options"][k] for k in keys]
        ans = keys.index(r["answer_idx"]) if r.get("answer_idx") in keys else None
    elif isinstance(r.get("choices"), dict):
        ch, labels = r["choices"].get("text"), r["choices"].get("label")
        ans = labels.index(r.get("answerKey")) if r.get("answerKey") in (labels or []) else None
    elif isinstance(r.get("choices"), list):
        ch, a = r["choices"], r.get("answer")
        ans = int(a) if isinstance(a, int) or str(a).isdigit() else (LET.index(a) if a in LET else None)
    if not ch or q is None:
        return None
    return _mc(q, [str(c) for c in ch], ans, expl, r.get("para"))


def conv_pair(r, f):
    u = r.get(f["u"])
    if f.get("inp") and str(r.get(f["inp"]) or "").strip():
        u = f"{u}\n\n{r[f['inp']]}"
    if f.get("ctx") and str(r.get(f["ctx"]) or "").strip():
        u = f"{r[f['ctx']]}\n\n{u}"
    if f.get("strip_wp"):
        u = re.sub(r"^\s*\[\s*\w+\s*\]\s*", "", str(u or ""))
    a = r.get(f["a"])
    if isinstance(a, list):
        a = a[0] if a else ""
    return _pair(u, a, r.get(f["sys"]) if f.get("sys") else None)


def conv_bigbench(r, f):
    t = r.get("targets") or []
    if not t:
        return None
    mct = r.get("multiple_choice_targets") or []
    u = str(r.get("inputs") or "").strip()
    if mct and len(mct) <= 8 and "Options" not in u and "choice" not in u.lower():
        u += "\nOptions: " + "; ".join(mct)
    return _pair(u, t[0])


def conv_nemotron(r, f):
    msgs = [x for x in (r.get("input") or []) if isinstance(x, dict)]
    return _msgs_from_roles(msgs + [{"role": "assistant", "content": r.get("output")}])


def conv_json_messages(r, f):
    v = r.get(f["msgs"])
    try:
        v = json.loads(v) if isinstance(v, str) else v
    except Exception:
        return None
    return _msgs_from_roles(v)


def conv_pubmedqa(r, f):
    ctx = " ".join((r.get("context") or {}).get("contexts") or [])
    q = f"{ctx}\n\nQuestion: {r.get('question')}\nAnswer yes, no or maybe, then explain briefly."
    return _pair(q, f"{str(r.get('final_decision', '')).capitalize()}. {r.get('long_answer', '')}")


SUJET_KEEP = {"qa", "qa_with_context", "qa_conversation", "yes_no_question", "sentiment_analysis"}


def conv_sujet(r, f):
    if r.get("task_type") not in SUJET_KEEP:
        return None
    if r.get("task_type") == "sentiment_analysis" and random.random() > 0.15:
        return None
    return _pair(r.get("inputs") or r.get("user_prompt"), r.get("answer"))


def conv_summarize(r, f):
    doc = str(r.get(f["doc"]) or "")
    if len(doc) > 6300:
        return None
    title = f" ({r.get(f['title'])})" if f.get("title") and r.get(f["title"]) else ""
    return _pair(f"Summarize {f['what']}{title}:\n\n{doc}", r.get(f["sum"]))


def conv_sql_gretel(r, f):
    u = f"{r.get('sql_prompt')}\n\nSchema:\n{r.get('sql_context')}"
    a = f"```sql\n{r.get('sql')}\n```\n{r.get('sql_explanation') or ''}"
    return _pair(u, a)


def conv_turns(r, f):
    msgs = []
    for t in r.get(f["msgs"]) or []:
        msgs += [{"role": "user", "content": t.get(f.get("u", "user"))}, {"role": "assistant", "content": t.get(f.get("a", "assistant"))}]
    return _msgs_from_roles(msgs)


def conv_wiki(r, f):
    md = str(r.get("markdown") or "")
    if len(md) < 400:
        return None
    md = md[:3500].rsplit("\n\n", 1)[0]
    q = random.choice(["Tell me about {t}.", "What is {t}?", "Give me an overview of {t}.", "Explain {t} in a few paragraphs."]).format(t=r.get("title"))
    return _pair(q, md)


def conv_casehold(r, f):
    ends = r.get("endings") or []
    lab = r.get("label")
    return _mc("Which holding best fits the <HOLDING> placeholder in this court excerpt?", ends, lab if isinstance(lab, int) else None, ctx=r.get("context"))


def conv_strategyqa(r, f):
    a = "Yes." if r.get("answer") else "No."
    facts = str(r.get("facts") or "").strip()
    return _pair(r.get("question"), a + (" " + facts if facts else ""))


def conv_persona_chat(r, f):
    lines = [l.strip() for l in str(r.get("Best Generated Conversation") or "").splitlines() if l.strip()]
    msgs = []
    for l in lines:
        m = re.match(r"User ?([12]):\s*(.*)", l)
        if not m:
            continue
        msgs.append({"role": "user" if m.group(1) == "1" else "assistant", "content": m.group(2)})
    return _msgs_from_roles(msgs) if len(msgs) >= 2 else None


def conv_title_abstract(r, f):
    return _pair(random.choice(["What is the paper \"{t}\" about?", "Summarize the research in \"{t}\"."]).format(t=" ".join(str(r.get("title", "")).split())),
                 " ".join(str(r.get("abstract") or "").split()))


def conv_fillmask(r, f):
    m, o = r.get("masked_paragraph"), r.get("original_paragraph")
    if not m or not o or "[MASK]" not in str(m):
        return None
    return _pair("Fill in each [MASK] in this history passage and give the completed paragraph:\n\n" + str(m), o)


def conv_problem_reasoning(r, f):
    a = str(r.get("reasoning") or "").strip()
    ans = str(r.get("answer") or "").strip()
    return _pair(r.get("problem"), (a + "\n\n" if a else "") + f"**Answer:** {ans}")


def conv_gamepattern(r, f):
    def j(x):
        return "\n".join(x) if isinstance(x, list) else str(x or "")
    a = f"**{r.get('pattern_name')}**: {r.get('description', '')}\n\n{j(r.get('content'))[:1500]}"
    if r.get("using_the_pattern"):
        a += "\n\n**Using the pattern:** " + j(r.get("using_the_pattern"))[:900]
    if r.get("consequences"):
        a += "\n\n**Consequences:** " + j(r.get("consequences"))[:700]
    return _pair(random.choice(["Explain the game design pattern \"{p}\".", "What is the \"{p}\" pattern in game design, and when should I use it?"]).format(p=r.get("pattern_name")), a)


def conv_translate(r, f):
    a, b = r.get(f["a"]), r.get(f["b"])
    if random.random() < 0.5:
        return _pair(f"Translate into {f['lb']}:\n\n{a}", b)
    return _pair(f"Translate into {f['la']}:\n\n{b}", a)


def _themes(v):
    if isinstance(v, str):
        try:
            import ast
            v = ast.literal_eval(v)
        except Exception:
            return []
    return v if isinstance(v, list) else []


def conv_geo(r, f):
    if r.get("city_id") is not None:
        return _pair(f"Tell me about the city of {r.get('name')}, {r.get('country_name')}.", r.get("description"))
    return _pair(f"Give me a short profile of {r.get('name')} ({r.get('continent_name')}).", r.get("description"))


def conv_myth(r, f):
    if r.get("myth_id") is not None:
        th = [t for t in _themes(r.get("themes")) if isinstance(t, dict)]
        if not th:
            return None
        body = "\n".join(f"- **{t.get('title')}**: {t.get('description')}" for t in th[:8])
        return _pair(f"What are the main myths and themes around {r.get('god_name')} in {r.get('pantheon_name')} mythology?", body)
    return _pair(f"Who is {r.get('name')} in {r.get('pantheon_name')} mythology?", r.get("description"))


CHATML = re.compile(r"<\|im_start\|>(\w+)\n(.*?)<\|im_end\|>", re.S)


def conv_chatml_text(r, f):
    return _msgs_from_roles([{"role": a, "content": b} for a, b in CHATML.findall(str(r.get(f["text"]) or ""))])


def conv_nested_messages(r, f):
    v = r.get(f["msgs"]) or {}
    return _msgs_from_roles(v.get("messages") if isinstance(v, dict) else v)


def conv_svamp(r, f):
    return _pair(r.get("question_concat") or f"{r.get('Body')} {r.get('Question')}", f"{r.get('Equation')} = {r.get('Answer')}\n\n**Answer: {r.get('Answer')}**")


def conv_gsm8k(r, f):
    a = re.sub(r"<<[^>]*>>", "", str(r.get("answer") or ""))
    a = re.sub(r"\n?####\s*(.*)$", r"\n\n**Answer: \1**", a.strip())
    return _pair(r.get("question"), a)


def conv_aqua(r, f):
    opts = r.get("options") or []
    letter = r.get("correct")
    q = str(r.get("question")) + "\n" + "\n".join(opts)
    return _pair(q, f"{r.get('rationale', '').strip()}\n\n**Answer: {letter}**")


def conv_constitution_in(r, f):
    return _pair(f"What does Article {r.get('article_number')} ({r.get('article_title')}) of the Constitution of India say?", r.get("text"))


def conv_chosen(r, f):
    v = r.get(f.get("msgs", "chosen"))
    if isinstance(v, str):
        return _pair(r.get("prompt"), v)
    return _msgs_from_roles(v)


def conv_messages(r, f):
    return _msgs_from_roles(r.get(f["msgs"]))


def conv_sharegpt(r, f):
    sysm = r.get("system") or r.get("system_prompt") or r.get("system_message")
    msgs = _msgs_from_roles(r.get(f["msgs"]), "from", "value")
    if msgs and sysm and msgs[0]["role"] != "system":
        msgs = [{"role": "system", "content": str(sysm)}] + msgs
    return msgs


# tool formats reuse the Mega Textbook helpers (Qwen3.5 XML calls, the app's '# Tools' block); the notebook fills this in:
# definition, tool_block, call, calls, xml_args, schema_type, hermes_convert
TOOL_HELPERS = {}


def conv_apigen(r, f):
    H = TOOL_HELPERS
    if not H:
        return None
    try:
        tools = json.loads(r["tools"]) if isinstance(r.get("tools"), str) else r.get("tools")
        answers = json.loads(r["answers"]) if isinstance(r.get("answers"), str) else (r.get("answers") or [])
    except Exception:
        return None
    defs = []
    for t in tools or []:
        params = []
        for pname, p in (t.get("parameters") or {}).items():
            p = p if isinstance(p, dict) else {}
            params.append({"name": pname, "type": H["schema_type"](p.get("type", "str")), "description": str(p.get("description", "")),
                           "required": "optional" not in str(p.get("type", "")).lower() and "default" not in p})
        defs.append(H["definition"](t.get("name", ""), t.get("description", ""), params))
    if not defs:
        return None
    if answers:
        out = H["calls"](*[H["call"](a["name"], **H["xml_args"](a.get("arguments"))) for a in answers])
    else:  # irrelevance rows: no tool fits the request
        names = ", ".join(t.get("name", "") for t in tools[:4])
        out = f"None of the available tools ({names}) can do that, so I won't call one. Tell me a bit more, or I can answer from what I know."
    return _pair(r.get("query"), out, H["tool_block"](defs))


HTC = re.compile(r"<tool_call>\s*(\{.*?\})\s*</tool_call>", re.S)


def conv_hermes(r, f):
    """Hermes function-calling rows -> the app's '# Tools' block + Qwen3.5 XML calls (tool results come back as user turns)."""
    H = TOOL_HELPERS
    if not H:
        return None
    msgs = []
    for turn in r.get("conversations") or []:
        role, val = turn.get("from"), str(turn.get("value") or "")
        if role == "system":
            blocks = [b for b in re.findall(r"<tools>\s*(.*?)\s*</tools>", val, re.S) if b.strip()]
            if not blocks:
                return None
            try:
                defs = json.loads(max(blocks, key=len))
            except Exception:
                return None
            msgs.append({"role": "system", "content": H["tool_block"](defs if isinstance(defs, list) else [defs])})
        elif role in ("human", "tool"):
            msgs.append({"role": "user", "content": val.strip()})
        elif role == "gpt":
            def rep(mm):
                try:
                    o = json.loads(mm.group(1))
                except Exception:
                    return mm.group(0)
                return H["call"](o["name"], **H["xml_args"](o.get("arguments")))
            msgs.append({"role": "assistant", "content": HTC.sub(rep, val).strip()})
    return _msgs_from_roles(msgs)


CONVERTERS = {k[5:]: v for k, v in globals().items() if k.startswith("conv_")}


def convert(entry, row):
    f = entry.get("fields") or {}
    if not _passes(row, f):
        return None
    try:
        return CONVERTERS[entry["format"]](row, f)
    except Exception:
        return None


# ---------------------------------------------------------------- quality
REFUSAL = re.compile(r"(?i)(as an ai (language )?model|i'?m (just )?an ai\b|i cannot (assist|help) with|i can'?t (assist|help) with that|"
                     r"i'm sorry,? but i (can'?t|cannot)|i do not have (personal|the ability)|my knowledge cutoff|i am not able to provide|"
                     r"as a large language model|i don'?t have personal (opinions|experiences))")
OTHER_ID = re.compile(r"(?i)\b(i am|i'm|my name is) (chatgpt|claude|gemini|bard|llama|qwen|mistral|deepseek|copilot|"
                      r"an? (openai|anthropic|google|meta|alibaba) (model|assistant|ai))\b|(trained|created|developed|made) by "
                      r"(openai|anthropic|google deepmind|meta ai|mistral ai|alibaba cloud|deepseek)")
JUNK = re.compile(r"(?i)(lorem ipsum|\bundefined\b\s*$|^\s*(n/?a|none|null)\s*$)")


def norm(s):
    return re.sub(r"\W+", " ", str(s).lower()).strip()


def first_user(m):
    return next((x["content"] for x in m if x["role"] == "user"), "")


def quality(m, max_chars=7000, allow_short=False):
    """Return None if the row is fine, else the reason it was dropped."""
    if not m or len(m) < 2 or m[-1]["role"] != "assistant":
        return "shape"
    a, u = m[-1]["content"].strip(), first_user(m).strip()
    if not a or not u:
        return "empty"
    if not allow_short and len(a) < 15 and not re.match(r"^(\*\*)?([A-J]\)|positive|negative|neutral|yes|no|true|false|<tool_call>)", a, re.I) and not re.search(r"\d", a):
        return "too_short"
    asst = [x["content"] for x in m if x["role"] == "assistant"]
    if any(REFUSAL.search(x) for x in asst):
        return "refusal"
    if any(OTHER_ID.search(x) for x in asst):
        return "identity"
    if any(x.count("```") % 2 for x in asst):
        return "broken_code"
    if JUNK.search(a):
        return "junk"
    if sum(len(x["content"]) for x in m) > max_chars:
        return "too_long"
    words = a.split()
    if len(words) > 40 and len(set(words)) / len(words) < 0.25:
        return "repetitive"
    return None


# ---------------------------------------------------------------- streaming
def stream_entry(entry, n, seed=3407, max_tries_factor=8, time_limit=150, buffer=1000, max_chars=7000):
    """Stream one registry entry and return (rows, stats)."""
    from datasets import load_dataset
    random.seed(seed + hash(entry["key"]) % 1000)
    stats = Counter()
    rows = []
    t0 = time.time()
    try:
        ds = load_dataset(entry["dataset"], entry.get("config"), split=entry["split"], streaming=True)
        ds = ds.shuffle(seed=seed, buffer_size=buffer)
        for r in ds:
            stats["tried"] += 1
            if stats["tried"] > n * max_tries_factor or time.time() - t0 > time_limit:
                break
            m = convert(entry, r)
            if not m:
                stats["unconvertible"] += 1
                continue
            why = quality(m, max_chars, entry.get("short_ok", False))
            if why:
                stats[why] += 1
                continue
            rows.append({"messages": m, "source": entry["key"], "topic": entry["topic"], "track": entry["track"]})
            if len(rows) >= n:
                break
    except Exception as e:
        stats["error"] = 1
        stats["error_msg"] = repr(e)[:200]
    stats["kept"] = len(rows)
    stats["seconds"] = round(time.time() - t0)
    return rows, stats


def stream_all(entries, parts_dir, workers=8, scale=1.0, **kw):
    """Stream many entries in parallel; each finished source is saved to parts_dir/<slug>.jsonl so a crash resumes."""
    import concurrent.futures as cf
    os.makedirs(parts_dir, exist_ok=True)
    out, report, lock = [], {}, threading.Lock()

    def one(e):
        p = f"{parts_dir}/{e['slug']}.jsonl"
        if os.path.exists(p):
            rows = [json.loads(l) for l in open(p, encoding="utf-8")]
            return e, rows, {"kept": len(rows), "cached": 1}
        rows, st = stream_entry(e, max(5, int(e["rows"] * scale)), **kw)
        if not st.get("error"):
            with open(p + ".tmp", "w", encoding="utf-8") as f:
                for r in rows:
                    f.write(json.dumps(r, ensure_ascii=False) + "\n")
            os.replace(p + ".tmp", p)
        return e, rows, st

    with cf.ThreadPoolExecutor(workers) as ex:
        futs = [ex.submit(one, e) for e in entries]
        for i, fu in enumerate(cf.as_completed(futs), 1):
            e, rows, st = fu.result()
            with lock:
                out += rows
                report[e["key"]] = dict(st)
            flag = "!!" if st.get("error") else "  "
            print(f"{flag}[{i:3d}/{len(entries)}] {e['key'][:58]:58s} kept {st.get('kept', 0):4d}" + (f"  {st.get('error_msg', '')}" if st.get("error") else ""), flush=True)
    return out, report


# ---------------------------------------------------------------- de-duplication
def exact_dedupe(rows):
    seen, out, dropped = set(), [], 0
    for r in rows:
        h = hashlib.sha1((norm(first_user(r["messages"]))[:3000] + "||" + norm(r["messages"][-1]["content"])[:500]).encode()).hexdigest()
        hp = hashlib.sha1(norm(first_user(r["messages"]))[:3000].encode()).hexdigest()
        if h in seen or (hp in seen and r.get("source") != "pocketmind"):
            dropped += 1
            continue
        seen.add(h)
        if r.get("source") != "pocketmind":
            seen.add(hp)
        out.append(r)
    return out, dropped


def _shingles(text, k=5):
    w = norm(text).split()
    if len(w) <= k:
        return {" ".join(w)} if w else set()
    return {" ".join(w[i:i + k]) for i in range(0, len(w) - k + 1)}


def near_dedupe(rows, threshold=0.8, num_perm=64, field="user", skip_sources=("pocketmind",)):
    """MinHash + LSH near-duplicate removal on the prompt (or the prompt+answer). Keeps the first row of each cluster."""
    from datasketch import MinHash, MinHashLSH
    lsh = MinHashLSH(threshold=threshold, num_perm=num_perm)
    out, dropped = [], 0
    for i, r in enumerate(rows):
        if r.get("source") in skip_sources:
            out.append(r)
            continue
        text = first_user(r["messages"]) if field == "user" else first_user(r["messages"]) + " " + r["messages"][-1]["content"]
        sh = _shingles(text[:4000])
        if len(sh) < 3:
            out.append(r)
            continue
        mh = MinHash(num_perm=num_perm)
        for s in sh:
            mh.update(s.encode("utf-8"))
        if lsh.query(mh):
            dropped += 1
            continue
        lsh.insert(str(i), mh)
        out.append(r)
    return out, dropped


def balance(rows, max_topic_share=0.22, max_source_share=0.03, seed=3407):
    """Cap any one topic and any one source so the mix stays broad. PocketMind rows are never capped here."""
    rng = random.Random(seed)
    rng.shuffle(rows)
    ext = [r for r in rows if r.get("source") != "pocketmind"]
    pm = [r for r in rows if r.get("source") == "pocketmind"]
    n = max(1, len(ext))
    t_cap, s_cap = int(max_topic_share * n), max(40, int(max_source_share * n))
    tc, sc, out, cut = Counter(), Counter(), [], 0
    for r in ext:
        if tc[r["topic"]] >= t_cap or sc[r["source"]] >= s_cap:
            cut += 1
            continue
        tc[r["topic"]] += 1
        sc[r["source"]] += 1
        out.append(r)
    return out + pm, cut


# ---------------------------------------------------------------- PocketMind drills over the knowledge catalog
CAT_TRACK = [
    (1, ["science", "math", "health", "medicine", "covid", "biology", "chemistry", "species", "animals", "space", "environment", "climate", "energy", "physics", "astronomy", "drugs", "nutrition", "academic", "research", "papers"]),
    (2, ["history", "geography", "geocoding", "geolocation", "countries", "country", "places", "city", "maps", "address", "postal", "languages", "language", "dictionary", "dictionaries", "words", "literature", "books", "quotes", "holidays", "calendar", "travel", "encyclopedia", "sanskrit", "people", "art & design", "museum"]),
    (3, ["government", "open data", "finance", "business", "currency", "currency exchange", "exchange", "rates", "market", "stock", "companies", "company", "bank", "jobs", "law", "economics", "statistics", "prices", "gold", "official", "public", "crypto"]),
    (4, ["music", "video", "anime", "entertainment", "games", "game", "art", "images", "pictures", "film", "movies", "photography", "design", "sound", "art & design"]),
    (5, ["weather", "transportation", "transport", "vehicle", "food & drink", "food", "recipes", "sports", "sports & fitness", "news", "random", "security", "code", "open source projects", "time", "events", "shopping", "product", "recalls"]),
]


def catalog_track(entry):
    t = set(x.lower() for x in entry.get("topics", []))
    best, score = 5, 0
    for tr, keys in CAT_TRACK:
        s = len(t & set(keys))
        if s > score:
            best, score = tr, s
    return best


STOP = set("a an the of for and or to in on with by from is are your you any get all over more find search free api apis data list lookup service".split())


def _kw(text, n=4):
    w = [x for x in re.findall(r"[A-Za-z0-9'-]+", str(text)) if x.lower() not in STOP]
    return " ".join(w[:n])


def catalog_drills(catalog, H, tracks=None, reps=1, ref_reps=1, seed=3407):
    """Rows that drill fast, efficient info gathering for every source in the knowledge catalog.

    H: helpers from the Mega Textbook PocketMind cell (U, call, calls, resp, kres, PM_SYS).
    Queryable sources (builtin/template) use the hand-written specs in catalog_drill_specs.py and rotate through:
    one tight lookup -> cite [source, date] -> stop; two-part questions -> two lookups in one turn (parallel);
    a too-wordy first query -> one tighter retry -> stop; offline -> say what could not be checked.
    Reference-only sources (the app names them but does not query them) teach the honest stop:
    point to the right source with its link, never invent an answer. Plus direct answers when no lookup is needed.
    """
    from catalog_drill_specs import S as SPECS
    rng = random.Random(seed)
    U, call, calls, resp, kres, PM_SYS = H["U"], H["call"], H["calls"], H["resp"], H["kres"], H["PM_SYS"]
    rows = []
    byid = {e["id"]: e for e in catalog}

    def row(tr, *turns):
        msgs = [{"role": "system", "content": PM_SYS}]
        for i, t in enumerate(turns):
            msgs.append({"role": "user" if i % 2 == 0 else "assistant", "content": t})
        rows.append({"messages": msgs, "source": "pocketmind", "topic": "pocketmind", "track": tr})

    def link(e):
        h = e.get("homepage") or ""
        return h if h.startswith("http") else ""

    def answer(name, title, snip, day):
        return f"{title}: {snip} [{name}, {day}]."

    specs = [(sid, tr, ex) for sid, (tr, exs) in SPECS.items() if sid in byid for ex in exs]
    for sid, (tr, exs) in SPECS.items():
        if sid not in byid or (tracks and tr not in tracks):
            continue
        e = byid[sid]
        name = e.get("name", sid)
        for k in range(reps):
            q, kq, topic, title, snip = exs[k % len(exs)]
            mode = (k + rng.random()) % 4 if reps > 1 else rng.random() * 4
            u, day = U(q)
            r = kres([name], [(title, snip, name, day, link(e))])
            if mode < 2:          # one tight lookup, cite, stop
                row(tr, u, call("knowledge_search", query=kq, topic=topic), resp(("knowledge_search", r)),
                    answer(name, title, snip, day) + rng.choice(["", " Want more detail?", ""]))
            elif mode < 3:        # two-part question -> both lookups at once
                sid2, tr2, (q2, kq2, topic2, title2, snip2) = rng.choice([x for x in specs if x[0] != sid])
                e2 = byid[sid2]; n2 = e2.get("name", sid2)
                u, day = U(f"Two quick ones: {q} Also, {q2[0].lower() + q2[1:]}")
                r2 = kres([n2], [(title2, snip2, n2, day, link(e2))])
                row(tr, u, calls(call("knowledge_search", query=kq, topic=topic), call("knowledge_search", query=kq2, topic=topic2)),
                    resp(("knowledge_search", kres([name], [(title, snip, name, day, link(e))])), ("knowledge_search", r2)),
                    f"1. {answer(name, title, snip, day)}\n2. {answer(n2, title2, snip2, day)}")
            elif mode < 3.6:      # too-wordy first query -> one tighter retry -> stop
                row(tr, u, call("knowledge_search", query=q.rstrip("?.!"), topic=topic), resp(("knowledge_search", f"no results from {name}.")),
                    call("knowledge_search", query=kq, topic=topic), resp(("knowledge_search", r)), answer(name, title, snip, day))
            else:                 # offline
                u, _ = U(q, "offline")
                row(tr, u, call("knowledge_search", query=kq, topic=topic),
                    resp(("knowledge_search", "offline: live sources unreachable. No offline packs installed. Say what could not be checked (CORE §13 offline rules).")),
                    f"I'm offline, so I couldn't check {name}. I'd rather not guess; ask me again once you're connected.")
    queryable = [byid[s] for s in SPECS if s in byid]
    for e in catalog:
        if e.get("kind") != "reference":
            continue
        tr = catalog_track(e)
        if tracks and tr not in tracks:
            continue
        desc = (e.get("description") or ", ".join(e.get("topics", [])[:3])).strip().rstrip(".")
        if not desc:
            continue
        for _ in range(ref_reps):
            q = rng.choice(["Can you find {d}?", "I need {d}.", "Where can I get {d}?", "Look up {d} for me."]).format(d=desc[0].lower() + desc[1:])
            kq = _kw(desc) or _kw(e.get("name"))
            u, day = U(q)
            searched = ", ".join(x.get("name", x["id"]) for x in rng.sample([x for x in queryable if catalog_track(x) == tr] or queryable, 2))
            r = f"no results from {searched}. Related public APIs (not queried): {e.get('name')} <{e.get('homepage', '')}>"
            row(tr, u, call("knowledge_search", query=kq, topic=(e.get("topics") or ["general"])[0]), resp(("knowledge_search", r)),
                f"My live sources came back empty. The right place for this is {e.get('name')}" + (f" ({link(e)})" if link(e) else "") +
                ", which I can't query directly, so I won't make up an answer. Open it there, or tell me more and I'll try another angle.")
    DIRECT = [("What's the boiling point of water at sea level?", "100 °C (212 °F)."), ("Who wrote Pride and Prejudice?", "Jane Austen, published in 1813."),
              ("What's the capital of Kenya?", "Nairobi."), ("How many bones are in the adult human body?", "206."),
              ("What does GDP stand for?", "Gross domestic product: the total value of goods and services an economy produces in a period."),
              ("What's a haiku?", "A three-line Japanese poem, traditionally 5, 7 and 5 syllables."),
              ("Speed of light?", "About 299,792 km per second in a vacuum."), ("What's the chemical symbol for gold?", "Au (from Latin aurum)."),
              ("When did World War II end?", "1945: May in Europe, September in the Pacific."), ("What is a sonnet?", "A 14-line poem, usually in iambic pentameter."),
              ("What's 15% of 80?", "12."), ("What is photosynthesis?", "Plants using light, water and CO2 to make sugar and release oxygen.")]
    for q, a in DIRECT * max(1, reps // 2):
        u, _ = U(q, rng.choice(["normal", "normal", "offline"]))
        row(5, u, a)
    rng.shuffle(rows)
    return rows


def stats_table(rows):
    by_src, by_topic = Counter(r["source"] for r in rows), Counter(r["topic"] for r in rows)
    return by_src, by_topic
