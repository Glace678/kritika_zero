"""【模块职责】单独验收 GV-72 的空目录初步完整性、自有 Java/C++ 冷编和产物读取。
【上游入口与下游输出】由交付工具的 preflight 子命令生成源码演练包、双份哈希与独立回读凭据。
【线程模型与不变量】只写新目录，依赖本机只读；不启动区服、不处理存档、不依赖上次产物。
【安全修改指南（供人类与轻量 AI 阅读）】不可把演练结果计作第九锁、GV-145 或最终替换包。
"""
import os
from pathlib import Path
from time import monotonic_ns

from zenith_cold_audit import claim, classes, observation, same, sources
from zenith_cold_inputs import external_inputs, materialize, original, recipe, require, reserve
from zenith_cold_plan import plan
from zenith_cold_run import available, launch, resolve, write


CODE = "GV-72"
ROOT = "clean/preliminary"
RECEIPT = ROOT + "/preflight.json"
NAMES = ("server", "native", "native.exports")
TOOLS = ("g++", "java", "javac", "jar", "nm")
ARCHIVE = "source-rehearsal.zip"
PRODUCTS = (("server", "classes/server.jar"), ("native", "libkritika_physics_next.so"))
CONTROL_FILES = (ARCHIVE, "cold/" + ARCHIVE, "inputs.json")
STAGES = tuple("cold/logs/" + name + suffix for name in NAMES for suffix in (".json", ".out", ".err"))
ARTIFACTS = tuple("cold/compiled/" + name for _, name in PRODUCTS)
EVIDENCE = (RECEIPT, *(ROOT + "/" + name for name in (*CONTROL_FILES, *STAGES, *ARTIFACTS)))


def compilers():
    return {name: original(resolve(name).resolve(strict=True)) for name in TOOLS}


def prep(roots, work):
    require(all(not work.is_relative_to(root) for root in roots.values()), "experiment under a source tree")
    require(work == work.absolute().resolve(), "indirect experiment directory")
    beginning = monotonic_ns()
    reserve(work)
    before = sorted(p.name for p in work.iterdir())
    capacity = available(work)
    code, local = recipe(roots), external_inputs(roots["server"])
    builds = compilers()
    bundle, files, dependencies = materialize(work, code, local)
    write(work / "inputs.json", {"code": files, "external": dependencies})
    extracted = monotonic_ns()
    return dict(before=before, capacity=capacity, archive=bundle, inputs=original(work / "inputs.json"),
                source_count=len(files), host_inputs_count=len(dependencies), started_ns=beginning,
                extracted_ns=extracted, compilers=builds, pid=os.getpid())


def run(roots, work):
    proof = prep(roots, work)
    cold = work / "cold"
    folders = [cold / leaf for leaf in ("compiled", "logs", "temp")]
    for folder in folders:
        reserve(folder)
    products = {}
    for step in plan():
        if step.label not in NAMES:
            continue
        row = launch(step, roots, *folders)
        write(folders[1] / (step.label + ".json"), row)
        require(row["exit"] == 0, "preliminary compile failed: " + step.label)
        products[step.label] = row
    proof.update(steps=products, ended_ns=monotonic_ns(), kind="zenith-preliminary-empty-source-v1",
                 formal_release=False)
    write(work / "preflight.json", proof)
    return review(roots, work)


def running_window(proof):
    fields = ("started_ns", "extracted_ns", "ended_ns")
    require(all(type(proof[k]) is int and proof[k] > 0 for k in fields), "invalid experiment clock")
    first, loaded, last = (proof[k] for k in fields)
    require(first < loaded < last and type(proof["pid"]) is int and proof["pid"] > 0, "experiment lifetime")
    require(proof["before"] == [], "experiment did not start empty")
    require(same(compilers(), proof["compilers"]), "different preliminary toolchain")
    return loaded, last


def checked_steps(cold, proof):
    beginning, ending = running_window(proof)
    seen = {proof["pid"]}
    rows = proof["steps"]
    require(set(rows) == set(NAMES), "preliminary plan changed")
    for step in plan():
        if step.label not in NAMES:
            continue
        row = rows[step.label]
        beginning = observation(row, step, beginning, seen)
        require(beginning <= ending, "process beyond experiment")
        for suffix, verify in ((".json", row), (".out", row["stdout"]), (".err", row["stderr"])):
            path = cold / "logs" / (step.label + suffix)
            observed = original(path)
            if suffix == ".json":
                observed = claim(path)
            require(same(observed, verify), "old or altered compiler log")
    for step, path in PRODUCTS:
        require(same(original(cold / "compiled" / path), rows[step]["product"]), "compiler product drift")
    return seen


def check_elf(cold):
    library = cold / "compiled/libkritika_physics_next.so"
    with library.open("rb") as stream:
        require(stream.read(6) == b"\x7fELF\x02\x01", "not a native shared image")
    declarations = cold / "input/client/engine_physics_next/zenith_bridge.def"
    names = declarations.read_text(encoding="utf-8").split("\nEXPORTS\n", 1)[1].split()
    exports = (cold / "logs/native.exports.out").read_text(encoding="utf-8")
    actual = {line.split()[-1] for line in exports.splitlines() if " T kpu_" in line}
    require(len(set(names)) == len(names) > 0 and set(names) <= actual, "missing native exports")
    return len(names)


def review(roots, work):
    proof = claim(work / "preflight.json")
    require(proof["kind"] == "zenith-preliminary-empty-source-v1" and proof["formal_release"] is False,
            "not a preliminary receipt")
    cold = work / "cold"
    require(not (work / ARCHIVE).samefile(cold / ARCHIVE), "archive transfer reused inode")
    captured = sources(work, proof, roots)
    require(proof["source_count"] == len(captured["code"]) and
            proof["host_inputs_count"] == len(captured["external"]), "wrong inventory counts")
    seen = checked_steps(cold, proof)
    nr = classes(cold / "compiled/classes/server.jar", captured)
    exports = check_elf(cold)
    return {"source_members": len(captured["code"]), "host_inputs": len(captured["external"]),
            "java_top_level": nr, "native_exports": exports, "compiler_processes": len(seen) - 1,
            "archive": proof["archive"],
            "products": {name: proof["steps"][name]["product"] for name, _ in PRODUCTS},
            "native_tcp": False, "native_windows": False, "formal_release": False}


def evaluate(context):
    for name in EVIDENCE:
        context.bound(name)
    result = review(context.roots, context.base / ROOT)
    shared = context.read("clean/build.json")
    require(same(shared["source"], context.source), "wrong frozen project")
    for name, product in result["products"].items():
        require(same(shared["steps"][name]["product"], product), "other cold build")
    return result
