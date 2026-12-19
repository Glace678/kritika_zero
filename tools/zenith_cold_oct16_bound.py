"""【模块职责】冷复算生产工坊的 Oct16 编码及软件 GLES 读回。
【上游入口与下游输出】绑定实际页面、完整顶点程序、双仓编译和三次采样。
【线程模型与不变量】证明判定只读，所有读取在固定同轮证据目录。
【安全修改指南】旧钉不替换，不把数学方向误差当作所有真实网格接缝验收。
"""

import ast
from hashlib import sha256
import re

from readability_lint import grammar
from zenith_camera_witness_verify import normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import window
from zenith_cold_duel_bound import BUILD, COLD_FILES, INDEX, JAR, LIB, SERVER, products
from zenith_cold_inputs import checked_file, digest, original, require
from zenith_cold_oct16 import ENCODER, PINNED, SHADER, VIEW, read_run
from zenith_cold_oklab_bound import Page


CODE = "EO-06"
ROOT = "geometry/oct16-bound/"
TRACE = ROOT + "trace.json"
PROBE = ROOT + "check.py"
PAGE = "model_viewer_upgrade/zenith.html"
ROUTES = "model_viewer_upgrade/zenith_geometry.py"
LANES = tuple(range(3))
FILES = tuple(ROOT + f"{slot}/{leaf}" for slot in LANES for leaf in ("arrays.npz", "result.json"))
EVIDENCE = (BUILD, INDEX, JAR, LIB, SERVER + ".json", TRACE, PROBE, *FILES)
RAW_EVIDENCE = tuple(dict.fromkeys((*EVIDENCE, *COLD_FILES)))


def walk(node):
    yield node
    for child in node.named_children:
        yield from walk(child)


def code(node):
    return re.sub(rb"\s+", b"", node.text).decode("utf-8")


def named_node(root, kind, name):
    found = []
    for node in walk(root):
        if node.type == kind:
            label = node.child_by_field_name("name")
            if label is not None and label.text.decode() == name:
                found.append(node)
    require(len(found) == 1, "missing/ambiguous Oct16 JavaScript path: " + name)
    return found[0]


def call_sites(node):
    return {code(item) for item in walk(node) if item.type == "call_expression"}


def valid_route(client):
    page = Page()
    page.feed(checked_file(client, PAGE).read_text(encoding="utf-8"))
    require("/zenith.js" in page.scripts and "mesh-canvas" in page.ids, "Oct16 served page missing binding")
    route = ast.parse(checked_file(client, ROUTES).read_text(encoding="utf-8"))
    maps = [node.value for node in route.body if isinstance(node, ast.Assign)
            and any(isinstance(item, ast.Name) and item.id == "ASSETS" for item in node.targets)]
    require(len(maps) == 1, "unresolved Oct16 serving map")
    table = ast.literal_eval(maps[0])
    require(table["/zenith"][0] == "zenith.html" and table["/zenith.js"][0] == "zenith_view.js",
            "Oct16 serving changed")
    functions = {node.name: node for node in route.body if isinstance(node, ast.FunctionDef)}
    packed = {ast.unparse(node) for node in ast.walk(functions["packed"]) if isinstance(node, ast.Call)}
    getter = {ast.unparse(node) for node in ast.walk(functions["get"]) if isinstance(node, ast.Call)}
    require("outline(vertices, model.faces, model.normals)" in packed, "server Oct16 encoder detached")
    require("handler.reply((ROOT / filename).read_bytes(), kind)" in getter, "unresolved Oct16 HTTP serving path")


# 和原版独立像素对账后允许的透视机位顶点程序；Oct16 解码函数的旧哈希仍须匹配。
PERSPECTIVE_VIEW_VERTEX = "ef4b5971c9871d1c9f7b2766de8cd7ee7a87a3697e85abfa180efa761cdacff8"

def reviewed_outline_use(shader):
    supplied = sha256(shader.encode()).hexdigest() == PERSPECTIVE_VIEW_VERTEX
    if supplied:
        paths = ("vec3 pointWithShell = point + shell * octDirection(outlineCode);",
                 "perspectivePreview(rotate(pointWithShell - studioOffset))",
                 "rotate(pointWithShell);")
        return all(path in shader for path in paths)
    return "rotate(point + shell * octDirection(outlineCode))" in shader


def check_view(path):
    parsed = grammar("javascript").parse(path.read_bytes()).root_node
    require(not parsed.has_error, "invalid Oct16 viewer JavaScript")
    klass = named_node(parsed, "class_declaration", "GeometryViewport")
    methods = {name: named_node(klass, "method_definition", name)
               for name in ("constructor", "attribute", "upload")}
    required = {
        "constructor": "compileProgram(gl,GLSL_VERTEX,GLSL_FRAGMENT)",
        "attribute": "gl.vertexAttribPointer(slot,size,kind,normalized,0,0)",
        "upload": "this.attribute(2,newInt16Array(mesh.oct),2,gl.SHORT,true)",
    }
    for name, method in methods.items():
        require(required[name] in call_sites(method), "unknown Oct16 attribute/GL program path: " + name)
    render = named_node(parsed, "function_declaration", "renderMesh")
    require("painter.upload(mesh)" in call_sites(render), "Oct16 mesh upload detached")
    vertex = named_node(parsed, "variable_declarator", "GLSL_VERTEX").child_by_field_name("value")
    shader = vertex.text.decode()
    snippets = re.findall(r"vec3 octDirection\(vec2 code\) \{[^}]+\}", shader)
    require(len(snippets) == 1 and sha256(snippets[0].encode()).hexdigest() == SHADER, "unknown Oct16 shader")
    require(re.search(r"layout\(location=2\) in vec2 outlineCode;", shader)
            and reviewed_outline_use(shader),
            "unresolved Oct16 vertex use")
    return sha256(vertex.text).hexdigest()


def origin(context):
    client = context.roots["client"]
    valid_route(client)
    pipeline = check_view(checked_file(client, VIEW))
    sources = {name: original(checked_file(client, name)) for name in (PAGE, ROUTES, VIEW, ENCODER)}
    binaries, finished = products(context)
    clause = authentic(context.read(INDEX))[CODE]["sha256"]
    key = normalized({"source": context.source, "sources": sources, "cold": context.proof[BUILD],
                      "pipeline": pipeline, "contract": clause, "kind": "oct16-native-software-v2"})
    return sources, binaries, finished, key


def seeds(key):
    selected = tuple(int(key[i:i + 8], 16) for i in (0, 8, 16))
    require(len(set(selected)) == len(LANES), "Oct16 sample identity collision")
    return selected


def path_for(slot, leaf):
    return ROOT + f"{slot}/{leaf}"


def one(context, np, job, slot, seed, prior, seen):
    files = {}
    for leaf in ("result.json", "arrays.npz"):
        artifact = context.bound(path_for(slot, leaf))
        require(0 < artifact.stat().st_size < 8 << 20, "Oct16 evidence size")
        files[f"{seed}/{leaf}"] = artifact
    prior = window(job, files[f"{seed}/result.json"], prior, seen)
    require(same(job["arrays"], original(files[f"{seed}/arrays.npz"])), "Oct16 pixels from different process")
    pid, values = read_run(np, files, seed)
    require(pid == job["pid"], "Oct16 reported process mismatch")
    return prior, values


def evaluate(context):
    import numpy as np

    sources, binaries, prior, key = origin(context)
    trace = context.read(TRACE)
    capture = context.bound(PROBE)
    require(digest(capture) == PINNED["check.py"], "unapproved Oct16 probe")
    expected = {"source": sources, "products": binaries, "challenge": key}
    require(all(same(trace[name], entry) for name, entry in expected.items()), "stale Oct16 challenge/source")
    reports, seen = [], set()
    for slot, (seed, job) in enumerate(zip(seeds(key), trace["runs"], strict=True)):
        prior, values = one(context, np, job, slot, seed, prior, seen)
        reports.append(values)
    require(len(seen) == len(LANES), "missing Oct16 independent process")
    return {"scope": "exact served Oct16 + software GLES", "runs": reports, "challenge": key,
            "shader_sha256": SHADER}


def present(base):
    path = base / ROOT
    return path.exists() or path.is_symlink()


def attempt(proof):
    return any(name.startswith(ROOT) for name in proof)


def capture_window(context, row, build):
    require(context.proof[BUILD] == build, "Oct16 cold build")
    require(set(row["evidence_hashes"]) == set(EVIDENCE), "Oct16 witness set")
    runs = context.read(TRACE)["runs"]
    require(row["pid"] == runs[0]["pid"] and row["start_ns"] <= runs[0]["start_ns"], "Oct16 process start")
    require(runs[-1]["end_ns"] <= row["end_ns"], "Oct16 process end")
