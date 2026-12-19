"""【模块职责】复算本轮真实 Oklab、排序耦合和 GLES 读回。
【上游入口与下游输出】固定页面链与可信软件采集器，读取双仓冷编及本轮挑战。
【线程模型与不变量】判定只读，所有采集顺序启动，判定期间不执行证物。
【安全修改指南】保持旧档 pin；新证不能替代原版客户端或硬件实测。
"""

from hashlib import sha256
from html.parser import HTMLParser
from itertools import product
from pathlib import Path
import re

from zenith_camera_witness_verify import normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import window
from zenith_cold_duel_bound import BUILD, COLD_FILES, INDEX, JAR, LIB, SERVER, products
from zenith_cold_inputs import checked_file, digest, original, require
from zenith_cold_oklab import PINNED, VERTEX_SHADER, read_run

CODE = "EO-10"
ROOT = "optics/oklab-bound/"
TRACE = ROOT + "trace.json"
MODULE = ROOT + "production-module.mjs"
CAPTURE = ("sample.mjs", "gles.py")
TAGS = tuple(range(3))
FILES = tuple(f"{mode}-{slot}.{ext}" for slot, (mode, ext) in product(
    TAGS, (("js", "json"), ("gles", "json"), ("gles", "npz"))))
EVIDENCE = tuple(dict.fromkeys((BUILD, INDEX, JAR, LIB, SERVER + ".json", TRACE, MODULE,
                               *(ROOT + name for name in (*CAPTURE, *FILES)))))
RAW_EVIDENCE = tuple(dict.fromkeys((*EVIDENCE, *COLD_FILES)))
REVISED_SHADER = "20c2438976f112f98a0f32a3e0566921408dcb5d79c3c6d09bd2d7196e795d4f"
PAGE = "model_viewer_upgrade/"
CHAIN = ("zenith.html", "zenith_optics.js", "zenith_view.js", "zenith_geometry.py")


class Page(HTMLParser):
    def __init__(self):
        super().__init__()
        self.scripts = set()
        self.ids = set()

    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        if tag == "script" and values.get("type") == "module":
            self.scripts.add(values.get("src"))
        if "id" in values:
            self.ids.add(values["id"])


def chain(client):
    files = {name: checked_file(client, PAGE + name) for name in CHAIN}
    source = {name: path.read_text(encoding="utf-8") for name, path in files.items()}
    page = Page()
    page.feed(source["zenith.html"])
    require("/zenith.js" in page.scripts and {"dye", "dye1", "dye2", "dye3", "dye-transport"} <= page.ids,
            "Oklab is not connected to the served page controls")
    routes = source["zenith_geometry.py"]
    for route, target in (("/zenith", "zenith.html"), ("/zenith.js", "zenith_view.js"),
                          ("/zenith-optics.js", "zenith_optics.js")):
        require(f'"{route}": ("{target}",' in routes, "Oklab served source changed route")
    view = source["zenith_view.js"]
    require("from '/zenith-optics.js'" in view and "\u0024{OKLAB_SHADER}" in view
            and "neutral = dyed(uvPreview.x" in view
            and "previewPalette(colors, target, amount)" in view, "Oklab not used by production shader chain")
    code = source["zenith_optics.js"]
    snippet = re.findall(r"export const OKLAB_SHADER = \x60([^\x60]+)\x60;", code)
    require(len(snippet) == 1, "missing Oklab shader")
    shader_sha = sha256(snippet[0].encode()).hexdigest()
    require(shader_sha in (VERTEX_SHADER, REVISED_SHADER),
            "unknown Oklab shader; requires independent shader review")
    return {name: original(path) for name, path in files.items()}, snippet[0]


def challenge(context, sources):
    require(same(context.read(BUILD)["source"], context.source), "not current double cold build")
    contract = authentic(context.read(INDEX))[CODE]["sha256"]
    return normalized({"scope": "zenith-oklab-cold-v1", "source": context.source, "pages": sources,
                       "receipt": context.proof[BUILD], "contract": contract})


def seeds(key):
    values = tuple(int(key[i:i + 8], 16) for i in (0, 8, 16))
    require(len(set(values)) == 3, "ambiguous Oklab sample identities")
    return values


def draws(seed):
    cursor = seed
    while True:
        cursor = (1664525 * cursor + 1013904223) % (1 << 32)
        yield cursor / (1 << 32)


def triplet(stream):
    return [next(stream) for _ in range(3)]


def check_samples(row, seed):
    stream = draws(seed)
    colors = [[0, 0, 0], [1, 1, 1], [1, 0, 0], [0, 1, 0], [0, 0, 1]]
    for _ in range(1536):
        colors.append([next(stream) for _ in range(3)])
    require(row["rgb"] == colors and len(row["mixtures"]) == 64, "Oklab stale challenge or changed inputs")
    for mixture in row["mixtures"]:
        for key in ("a", "b"):
            expected = [triplet(stream) for _ in range(3)]
            require(mixture[key] == expected, "Oklab palette input not from challenge")
        require(mixture["amount"] == next(stream), "Oklab palette strength not from challenge")


def origins(context):
    sources, shader = chain(context.roots["client"])
    meta, finish = products(context)
    key = challenge(context, sources)
    return sources, shader, meta, finish, key


def paths(slot):
    return tuple(ROOT + f"{mode}-{slot}.{ext}"
                 for mode, ext in (("js", "json"), ("gles", "json"), ("gles", "npz")))


def validate_run(context, np, pair, slot, seed, shader, now, seen):
    js, gles, pixels = paths(slot)
    one, two = pair
    files = (context.bound(js), context.bound(gles), context.bound(pixels))
    for file in files:
        require(0 < file.stat().st_size < 8 << 20, "Oklab raw size")
    check_samples(context.read(js), seed)
    now = window(one, files[0], now, seen)
    now = window(two, files[1], now, seen)
    require(same(two["pixels"], original(files[2])) and two["from_js"] == context.proof[js],
            "wrong readback input or archive")
    aliases = dict(zip((f"js-{seed}.json", f"gles-{seed}.json", f"gles-{seed}.npz"), files, strict=True))
    pids, result = read_run(np, aliases, seed, shader, sha256(shader.encode()).hexdigest())
    require(pids == (one["pid"], two["pid"]), "Oklab report not from measured process")
    return now, result


def evaluate(context):
    import numpy as np

    sources, shader, meta, start, key = origins(context)
    trace = context.read(TRACE)
    expected = {"source": sources, "products": meta, "challenge": key}
    require(all(same(trace[name], value) for name, value in expected.items()), "Oklab stale cold receipt")
    for filename in CAPTURE:
        require(digest(context.bound(ROOT + filename)) == PINNED[filename], "unapproved Oklab capture")
    require(same(original(context.bound(MODULE)), sources["zenith_optics.js"]), "wrong Node module copy")
    seen, results = set(), []
    for slot, (seed, pair) in enumerate(zip(seeds(key), trace["runs"], strict=True)):
        start, values = validate_run(context, np, pair, slot, seed, shader, start, seen)
        results.append(values)
    require(len(seen) == 6, "need six independent numerical processes")
    return {"challenge": key, "shader_sha256": sha256(shader.encode()).hexdigest(), "runs": results,
            "scope": "Linux exact served-source and software GLES"}


def attempt(proof):
    return any(name.startswith(ROOT) for name in proof)


def present(base):
    path = base / ROOT
    return path.exists() or path.is_symlink()


def capture_window(context, row, build):
    require(context.proof[BUILD] == build, "Oklab cold build")
    require(set(row["evidence_hashes"]) == set(EVIDENCE), "Oklab raw witness set")
    runs = context.read(TRACE)["runs"]
    first, last = runs[0][0], runs[-1][-1]
    require(row["pid"] == first["pid"] and row["start_ns"] <= first["start_ns"], "Oklab capture start")
    require(last["end_ns"] <= row["end_ns"], "Oklab capture end")
