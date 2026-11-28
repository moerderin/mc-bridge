"""Read-only file tools for the MC Bridge MCP server (mcbridge_mcp.py).

Standard library only. mcbridge_mcp.py appends TOOLS to its own list; this module
does not import it.

Everything here reads files inside the instance folder. Nothing is written, deleted,
renamed or executed, and the game, its ports and the network are never contacted.
Results come straight from files. Config and script files can hold secrets, so the
output is only masked for IPv4 addresses.
"""
import json
import os
import re
import time
import zipfile
from pathlib import Path


def _instance_dir() -> Path:
    env = os.environ.get("MCBRIDGE_DIR")
    if env:
        # Same rule as mcbridge_mcp.py: the MCBRIDGE_DIR folder's parent is the instance.
        return Path(env).parent
    # <instance>/mc-bridge-dev/bridge/filetools.py -> <instance>
    return Path(__file__).resolve().parents[2]


INSTANCE = _instance_dir()
ROOT = INSTANCE.resolve()

MAX_FILE_BYTES = 1024 * 1024
READ_MAX_LINES = 400
READ_MAX_CHARS = 40000
SEARCH_MAX_CHARS = 40000
RECIPE_MAX_CHARS = 20000
LINE_MAX_CHARS = 500
QUEST_EXCERPT_LINES = 30

TEXT_EXTS = {".js", ".json", ".json5", ".txt", ".snbt", ".toml", ".cfg", ".properties", ".md", ".yml", ".yaml"}
PROTECTED_DIRS = {"saves", "journeymap", "mcbridge", "logs", "crash-reports"}
PROTECTED_FILES = {"options.txt", "servers.dat", "usercache.json", ".mcp.json", "manifest.json", "minecraftinstance.json"}
SECRET_RE = re.compile(r"token|secret|password|apikey", re.IGNORECASE)
IPV4_RE = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")

# area name -> (folder relative to the instance, prune "assets" folders from walks)
AREAS = {
    "kubejs": ("kubejs", True),
    "kubejs_assets": ("kubejs/assets", False),
    "config": ("config", False),
    "defaultconfigs": ("defaultconfigs", False),
    "quests": ("config/ftbquests", False),
    "books": ("patchouli_books", False),
}

_RECIPE_ENTRY_RE = re.compile(r"^data/([^/]+)/recipes/(.+)\.json$")
_NS_RE = re.compile(r"^[a-z0-9_.-]+$")
_RPATH_RE = re.compile(r"^[a-z0-9_./-]+$")
_QUESTS_KEY_RE = re.compile(r"(?<![\w.])quests:\s*\[")
_LANG_KEY_RE = re.compile(r"\{([A-Za-z0-9_.\-]+)\}")
_SNBT_STR_KEYS = {
    k: re.compile(r'(?<![\w.])' + k + r':\s*"((?:[^"\\]|\\.)*)"') for k in ("title", "id")
}

# Cache for the recipe index and the lang map. Both are per-process.
_IDX = {"stamp": None, "map": {}, "jars": 0, "entries": 0, "errors": [], "seconds": 0.0, "namespaces": set()}
_LANG = {"key": None, "map": {}, "sources": []}


# ---- helpers ----

def _mask(s: str) -> str:
    return IPV4_RE.sub("x.x.x.x", s)


def _clip(s: str) -> str:
    return s if len(s) <= LINE_MAX_CHARS else s[:LINE_MAX_CHARS] + " ...[line cut]"


def _rel(p) -> str:
    return Path(p).resolve().relative_to(ROOT).as_posix()


def _clamp_int(v, default: int, lo: int, hi: int, name: str) -> int:
    if v is None or v == "":
        return default
    try:
        n = int(v)
    except (TypeError, ValueError):
        raise ValueError(f"{name} must be an integer")
    return max(lo, min(hi, n))


def _check_name(name: str) -> None:
    low = name.lower()
    if low in PROTECTED_DIRS or low in PROTECTED_FILES:
        raise ValueError(f"'{name}' is a protected name and is never read")
    if SECRET_RE.search(name):
        raise ValueError(f"'{name}' has a token/secret/password/apikey name and is never read")


def _area(name):
    key = name.strip().lower() if isinstance(name, str) else ""
    if key in PROTECTED_DIRS:
        raise ValueError(f"area '{key}' is protected and is never read")
    if key not in AREAS:
        raise ValueError(f"unknown area {name!r}; use one of: " + ", ".join(AREAS))
    rel, prune = AREAS[key]
    base = (INSTANCE / rel).resolve()
    if not base.is_relative_to(ROOT) or not base.is_dir():
        raise FileNotFoundError(f"area folder not found in the instance: {rel}")
    return key, base, prune


def _resolve_inside(base: Path, rel) -> Path:
    """Resolve a caller-supplied relative path and prove it stays inside base."""
    if not isinstance(rel, str) or not rel.strip():
        raise ValueError("path is required")
    if "\x00" in rel:
        raise ValueError("invalid path")
    raw = rel.strip()
    if re.match(r"^[A-Za-z]:", raw) or raw.startswith(("/", "\\", "~")):
        raise ValueError("absolute and drive-letter paths are not allowed; give a path relative to the area")
    parts = [p for p in raw.replace("\\", "/").split("/") if p not in ("", ".")]
    if any(p == ".." for p in parts):
        raise ValueError("'..' is not allowed")
    if not parts:
        raise ValueError("path is empty")
    cur = base
    for p in parts:
        if ":" in p:
            raise ValueError("':' is not allowed in path names")
        _check_name(p)
        cur = cur / p
        if cur.is_symlink():
            raise ValueError("symlinks are not followed")
    target = cur.resolve()
    if not target.is_relative_to(base):
        raise ValueError("path resolves outside its area")
    return target


def _walk_text_files(base: Path, prune_assets: bool):
    """Yield readable text files under base, skipping protected and secret-named items and symlinks."""
    for root, dirs, files in os.walk(base):
        rp = Path(root)
        keep = []
        for d in sorted(dirs):
            low = d.lower()
            if low in PROTECTED_DIRS or SECRET_RE.search(d):
                continue
            if prune_assets and low == "assets":
                continue
            if (rp / d).is_symlink():
                continue
            keep.append(d)
        dirs[:] = keep
        for f in sorted(files):
            p = rp / f
            if p.suffix.lower() not in TEXT_EXTS:
                continue
            if f.lower() in PROTECTED_FILES or SECRET_RE.search(f):
                continue
            if p.is_symlink() or not p.resolve().is_relative_to(base):
                continue
            yield p


def _read_lines(p: Path) -> list:
    size = p.stat().st_size
    if size > MAX_FILE_BYTES:
        raise ValueError(f"file is {size:,} bytes; the limit is 1 MB")
    data = p.read_bytes()
    if b"\x00" in data:
        raise ValueError("file looks binary")
    return data.decode("utf-8", errors="replace").splitlines()


# ---- read_pack_file ----

def read_pack_file(a: dict) -> dict:
    key, base, prune = _area(a.get("area"))
    target = _resolve_inside(base, a.get("path"))
    if prune and any(x.lower() == "assets" for x in target.relative_to(base).parts):
        raise ValueError("files under kubejs/assets are read with area 'kubejs_assets'")
    if not target.is_file():
        raise FileNotFoundError(f"no such file in area {key}: {a.get('path')}")
    if target.suffix.lower() not in TEXT_EXTS:
        raise ValueError("only text files can be read: " + ", ".join(sorted(TEXT_EXTS)))

    start = _clamp_int(a.get("start_line"), 1, 1, 10**9, "start_line")
    end = _clamp_int(a.get("end_line"), start + 199, 1, 10**9, "end_line")
    if end < start:
        raise ValueError("end_line must be >= start_line")
    line_capped = False
    if end - start + 1 > READ_MAX_LINES:
        end = start + READ_MAX_LINES - 1
        line_capped = True

    lines = _read_lines(target)
    out = []
    used = 0
    char_capped = False
    last = None
    for n in range(start, min(end, len(lines)) + 1):
        row = f"{n:>6}: {_clip(_mask(lines[n - 1]))}"
        if used + len(row) + 1 > READ_MAX_CHARS:
            char_capped = True
            break
        out.append(row)
        used += len(row) + 1
        last = n
    return {
        "area": key,
        "file": _rel(target),
        "total_lines": len(lines),
        "start_line": start,
        "returned_through_line": last,
        "lines_returned": len(out),
        "line_cap_applied": line_capped,
        "char_cap_applied": char_capped,
        "text": "\n".join(out),
        "note": "Read straight from the file, which may hold secrets (config and scripts). IPv4 addresses are masked as x.x.x.x.",
    }


# ---- search_pack_files ----

def search_pack_files(a: dict) -> dict:
    text = a.get("text")
    if not isinstance(text, str) or not text.strip():
        raise ValueError("text is required")
    needle = text.strip().lower()
    if len(needle) > 200:
        raise ValueError("text must be 200 characters or fewer")
    key, base, prune = _area(a.get("area"))
    max_results = _clamp_int(a.get("max_results"), 30, 1, 200, "max_results")
    context = _clamp_int(a.get("context"), 2, 0, 10, "context")

    hits = []
    used = 0
    total_hits = 0
    scanned = 0
    skipped_large = 0
    skipped_binary = 0
    out_truncated = False
    for p in _walk_text_files(base, prune):
        if p.stat().st_size > MAX_FILE_BYTES:
            skipped_large += 1
            continue
        try:
            lines = _read_lines(p)
        except ValueError:
            skipped_binary += 1
            continue
        scanned += 1
        for idx, line in enumerate(lines):
            if needle not in line.lower():
                continue
            total_hits += 1
            if out_truncated or len(hits) >= max_results:
                continue
            lo = max(0, idx - context)
            hi = min(len(lines), idx + context + 1)
            hit = {
                "file": _rel(p),
                "line": idx + 1,
                "match": _clip(_mask(line)),
                "before": [f"{n + 1}: {_clip(_mask(lines[n]))}" for n in range(lo, idx)],
                "after": [f"{n + 1}: {_clip(_mask(lines[n]))}" for n in range(idx + 1, hi)],
            }
            size = len(json.dumps(hit, ensure_ascii=False))
            if used + size > SEARCH_MAX_CHARS:
                out_truncated = True
                continue
            hits.append(hit)
            used += size

    return {
        "area": key,
        "folder": _rel(base),
        "query": text.strip(),
        "total_hits": total_hits,
        "returned_hits": len(hits),
        "files_scanned": scanned,
        "files_skipped_over_1mb": skipped_large,
        "files_skipped_binary": skipped_binary,
        "output_truncated": out_truncated,
        "hits": hits,
        "note": (
            "Case-insensitive substring search. Results come straight from files, including config and "
            "script files that can hold secrets. IPv4 addresses are masked. Protected folders and names "
            "containing token, secret, password or apikey are skipped."
        ),
    }


# ---- read_recipe_source ----

def _mods_stamp(mods: Path):
    if not mods.is_dir():
        return None
    jars = list(mods.glob("*.jar"))
    newest = mods.stat().st_mtime_ns
    for jar in jars:
        try:
            newest = max(newest, jar.stat().st_mtime_ns)
        except OSError:
            pass
    return (newest, len(jars))


def _index_mods(mods: Path, stamp) -> None:
    t0 = time.perf_counter()
    index = {}
    errors = []
    jars = 0
    entries = 0
    namespaces = set()
    for jar in sorted(mods.glob("*.jar")):
        jars += 1
        try:
            with zipfile.ZipFile(jar) as zf:
                for name in zf.namelist():
                    m = _RECIPE_ENTRY_RE.match(name)
                    if m:
                        ns, rp = m.group(1), m.group(2)
                        index.setdefault((ns, rp), []).append((jar.name, name))
                        namespaces.add(ns)
                        entries += 1
        except (zipfile.BadZipFile, OSError) as e:
            errors.append(f"{jar.name}: {e}")
    _IDX.update(
        stamp=stamp,
        map=index,
        jars=jars,
        entries=entries,
        errors=errors,
        seconds=time.perf_counter() - t0,
        namespaces=namespaces,
    )


def _recipe_hint(ns: str, rp: str) -> str:
    base = (
        "Not found as a file in mods/ or kubejs/data. Recipes made by KubeJS scripts or custom registries "
        "(for example the pack's Masterful Machinery recipes) are not files: use search_pack_files with the "
        "item id in area 'kubejs'."
    )
    if ns not in _IDX["namespaces"]:
        base += (f" No jar in mods/ has data/{ns}/recipes/ at all."
                 + (" Vanilla minecraft: recipes ship in the game jar, not in mods/." if ns == "minecraft" else ""))
    else:
        base += f" Namespace '{ns}' does exist in mods/, but has no recipe at this path."
    return base


def read_recipe_source(a: dict) -> dict:
    raw = a.get("recipe_id")
    if not isinstance(raw, str) or not raw.strip():
        raise ValueError("recipe_id is required, e.g. mekanism:crushing/iron")
    rid = raw.strip()
    if rid.endswith(".json"):
        rid = rid[:-5]
    if ":" in rid:
        ns, rp = rid.split(":", 1)
    else:
        ns, rp = "minecraft", rid
    if (not _NS_RE.match(ns) or not _RPATH_RE.match(rp) or ".." in rp
            or rp.startswith("/") or rp.endswith("/") or "//" in rp):
        raise ValueError("recipe_id must look like namespace:path, e.g. mekanism:crushing/iron")

    mods = INSTANCE / "mods"
    stamp = _mods_stamp(mods)
    rebuilt = False
    if stamp != _IDX["stamp"]:
        _index_mods(mods, stamp)
        rebuilt = True

    matches = []
    budget = RECIPE_MAX_CHARS
    for jar_name, entry in _IDX["map"].get((ns, rp), []):
        if budget <= 0:
            matches.append({"source": f"mods/{jar_name}", "entry": entry, "omitted": "output cap reached"})
            continue
        try:
            with zipfile.ZipFile(mods / jar_name) as zf:
                data = zf.read(entry).decode("utf-8", errors="replace")
        except (zipfile.BadZipFile, OSError, KeyError) as e:
            matches.append({"source": f"mods/{jar_name}", "entry": entry, "error": str(e)})
            continue
        shown = _mask(data[:budget])
        budget -= len(shown)
        matches.append({
            "source": f"mods/{jar_name}",
            "entry": entry,
            "chars": len(data),
            "text_truncated": len(data) > len(shown),
            "text": shown,
        })

    kroot = (INSTANCE / "kubejs" / "data").resolve()
    if kroot.is_dir() and kroot.is_relative_to(ROOT):
        try:
            kp = _resolve_inside(kroot, f"{ns}/recipes/{rp}.json")
        except ValueError:
            kp = None
        if kp is not None and kp.is_file():
            data = _mask(_read_lines_text(kp))
            shown = data[:max(budget, 0)]
            matches.append({
                "source": "kubejs/data",
                "entry": _rel(kp),
                "chars": len(data),
                "text_truncated": len(data) > len(shown),
                "text": shown,
            })

    result = {
        "recipe_id": f"{ns}:{rp}",
        "found": bool(matches),
        "match_count": len(matches),
        "matches": matches,
        "index": {
            "jars_indexed": _IDX["jars"],
            "recipe_entries_indexed": _IDX["entries"],
            "index_rebuilt_this_call": rebuilt,
            "index_build_seconds": round(_IDX["seconds"], 3),
            "jar_read_errors": _IDX["errors"][:10],
        },
    }
    if not matches:
        result["hint"] = _recipe_hint(ns, rp)
    return result


def _read_lines_text(p: Path) -> str:
    size = p.stat().st_size
    if size > MAX_FILE_BYTES:
        raise ValueError(f"file is {size:,} bytes; the limit is 1 MB")
    return p.read_bytes().decode("utf-8", errors="replace")


# ---- search_quests ----

def _scan(s: str):
    """Per character: brace/bracket depth before it, and whether it is inside a quoted string."""
    dep = [0] * len(s)
    ins = [False] * len(s)
    depth = 0
    in_str = False
    i = 0
    n = len(s)
    while i < n:
        c = s[i]
        dep[i] = depth
        if in_str:
            ins[i] = True
            if c == "\\" and i + 1 < n:
                dep[i + 1] = depth
                ins[i + 1] = True
                i += 2
                continue
            if c == '"':
                in_str = False
        elif c == '"':
            in_str = True
        elif c in "{[":
            depth += 1
        elif c in "}]":
            depth -= 1
        i += 1
    return dep, ins


def _value_at(s: str, dep, ins, key: str, depth: int):
    for m in _SNBT_STR_KEYS[key].finditer(s):
        if dep[m.start()] == depth and not ins[m.start()]:
            return m.group(1)
    return None


def _quest_blocks(s: str, dep, ins) -> list:
    """(start, end) of each quest {...} inside the chapter's top-level quests: [ ... ] list."""
    blocks = []
    key = None
    for mm in _QUESTS_KEY_RE.finditer(s):
        if dep[mm.start()] == 1 and not ins[mm.start()]:
            key = mm
            break
    if key is None:
        return blocks
    n = len(s)
    j = key.end()
    while j < n:
        if ins[j]:
            j += 1
            continue
        c = s[j]
        if c == "]" and dep[j] == 2:
            break
        if c == "{" and dep[j] == 2:
            k = j + 1
            while k < n and not (s[k] == "}" and dep[k] == 3 and not ins[k]):
                k += 1
            if k >= n:
                break
            blocks.append((j, k + 1))
            j = k + 1
            continue
        j += 1
    return blocks


def _lang_map() -> dict:
    files = sorted((INSTANCE / "kubejs" / "assets").glob("*/lang/en_us.json"),
                   key=lambda f: f.parent.parent.name == "ftbquestlocalizer")
    key = tuple((str(f), f.stat().st_mtime_ns) for f in files if f.is_file())
    if key != _LANG["key"]:
        merged = {}
        sources = []
        for f in files:
            if not f.is_file() or f.is_symlink():
                continue
            try:
                data = json.loads(_read_lines_text(f))
            except (ValueError, OSError):
                continue
            if isinstance(data, dict):
                merged.update({k: v for k, v in data.items() if isinstance(v, str)})
                sources.append(_rel(f))
        _LANG.update(key=key, map=merged, sources=sources)
    return _LANG["map"]


def _resolve_lang(s: str, lang: dict) -> str:
    return _LANG_KEY_RE.sub(lambda m: lang.get(m.group(1), m.group(0)), s)


def search_quests(a: dict) -> dict:
    text = a.get("text")
    if not isinstance(text, str) or not text.strip():
        raise ValueError("text is required")
    needle = text.strip().lower()
    max_results = _clamp_int(a.get("max_results"), 20, 1, 100, "max_results")

    chapters = (INSTANCE / "config" / "ftbquests" / "quests" / "chapters").resolve()
    if not chapters.is_dir() or not chapters.is_relative_to(ROOT):
        return {
            "found": False,
            "looked_in": ["config/ftbquests/quests/chapters (not found)"],
            "message": (
                "No FTB Quests chapter folder at config/ftbquests/quests/chapters, so quests were not searched. "
                "Nothing was guessed from other folders."
            ),
        }

    lang = _lang_map()
    hits = []
    used = 0
    truncated = False
    total_hits = 0
    quests_scanned = 0
    chapters_scanned = 0
    chapters_skipped = 0
    for p in sorted(chapters.glob("*.snbt")):
        if p.is_symlink() or p.name.lower() in PROTECTED_FILES or SECRET_RE.search(p.name):
            chapters_skipped += 1
            continue
        if p.stat().st_size > MAX_FILE_BYTES:
            chapters_skipped += 1
            continue
        s = p.read_text(encoding="utf-8", errors="replace")
        chapters_scanned += 1
        dep, ins = _scan(s)
        ch_title = _value_at(s, dep, ins, "title", 1)
        ch_title = _resolve_lang(ch_title, lang) if ch_title else None
        for start, end in _quest_blocks(s, dep, ins):
            quests_scanned += 1
            bt = s[start:end]
            bdep, bins = _scan(bt)
            q_id = _value_at(bt, bdep, bins, "id", 1)
            q_title = _value_at(bt, bdep, bins, "title", 1)
            q_title = _resolve_lang(q_title, lang) if q_title else None
            lines = bt.splitlines()
            resolved = [_resolve_lang(line, lang) for line in lines]
            match_idx = [i for i, line in enumerate(resolved) if needle in line.lower()]
            if not match_idx:
                continue
            total_hits += 1
            if truncated or len(hits) >= max_results:
                continue
            first = match_idx[0]
            lo = max(0, first - 8)
            excerpt = [_clip(_mask(resolved[i].strip())) for i in range(lo, min(len(lines), lo + QUEST_EXCERPT_LINES))]
            hit = {
                "chapter_file": _rel(p),
                "chapter_title": ch_title,
                "quest_id": q_id,
                "quest_title": q_title,
                "matching_lines": len(match_idx),
                "excerpt": excerpt,
            }
            size = len(json.dumps(hit, ensure_ascii=False))
            if used + size > SEARCH_MAX_CHARS:
                truncated = True
                continue
            hits.append(hit)
            used += size

    return {
        "found": True,
        "data_folder": "config/ftbquests/quests/chapters",
        "chapters_scanned": chapters_scanned,
        "chapters_skipped": chapters_skipped,
        "quests_scanned": quests_scanned,
        "total_hits": total_hits,
        "returned_hits": len(hits),
        "output_truncated": truncated,
        "lang_files_used": _LANG["sources"],
        "hits": hits,
        "note": (
            "Quest data is read from SNBT files. Translation keys are resolved from "
            "kubejs/assets/*/lang/en_us.json where a key exists; unresolved keys stay as they are. "
            "Only quests/chapters is searched (not reward_tables or chapter_groups). Matching is a case-insensitive "
            "substring over each quest block, so an item id such as botania:lexicon matches reward and task lines. "
            "Results come straight from files; IPv4 addresses are masked."
        ),
    }


# ---- tool table (mcbridge_mcp.py adds these to its TOOLS list) ----

_AREA_PROP = {
    "type": "string",
    "enum": list(AREAS),
    "description": (
        "kubejs (kubejs/, skips assets), kubejs_assets (kubejs/assets/), config, defaultconfigs, "
        "quests (config/ftbquests), books (patchouli_books)"
    ),
}

TOOLS = [
    {
        "name": "read_recipe_source",
        "description": (
            "Recipe JSON for an id such as mekanism:crushing/iron, read from data/<ns>/recipes/<path>.json in every jar "
            "in mods/ and from kubejs/data. Reads files directly; the game is not contacted. Recipes made by KubeJS "
            "scripts or custom registries are not files: use search_pack_files in area kubejs. Text capped at 20,000 "
            "characters. Results come straight from files."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "recipe_id": {"type": "string", "description": "namespace:path, e.g. mekanism:crushing/iron"},
            },
            "required": ["recipe_id"],
        },
        "call": read_recipe_source,
    },
    {
        "name": "search_pack_files",
        "description": (
            "Case-insensitive text search over one instance area. Returns file, line, match and context lines. "
            "Files over 1 MB are skipped. Results come straight from files, including config and script files that "
            "can hold secrets; names containing token, secret, password or apikey and protected folders (saves, "
            "journeymap, mcbridge, logs, crash-reports) are skipped."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "substring to find, up to 200 characters"},
                "area": _AREA_PROP,
                "max_results": {"type": "integer", "description": "1-200, default 30"},
                "context": {"type": "integer", "description": "lines before and after each hit, 0-10, default 2"},
            },
            "required": ["text", "area"],
        },
        "call": search_pack_files,
    },
    {
        "name": "read_pack_file",
        "description": (
            "Read lines of one text file in an area (same area names as search_pack_files). path is relative to the "
            "area. Max 400 lines and 40,000 characters per call. Results come straight from files and may include "
            "secrets from config files; protected and secret-named files are refused."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "area": _AREA_PROP,
                "path": {"type": "string", "description": "path relative to the area, e.g. server_scripts/tags.js"},
                "start_line": {"type": "integer", "description": "first line, default 1"},
                "end_line": {"type": "integer", "description": "last line, default start_line + 199, max 400 lines"},
            },
            "required": ["area", "path"],
        },
        "call": read_pack_file,
    },
    {
        "name": "search_quests",
        "description": (
            "Find FTB Quests (config/ftbquests/quests/chapters) whose title, description, task or reward text contains "
            "the text, such as an item id or a word. Per hit: chapter file, quest id and title, and an excerpt of the "
            "quest block (up to 30 lines). Translation keys are resolved from kubejs/assets lang files. Results come "
            "straight from files."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "item id or word to find"},
                "max_results": {"type": "integer", "description": "1-100, default 20"},
            },
            "required": ["text"],
        },
        "call": search_quests,
    },
]
