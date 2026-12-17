"""【模块职责】独立复核冷编演练，不用命令行的自报成功替代二进制、日志与解包证据。
【上游入口与下游输出】重放只读，要求所用的源码及本地依赖仍在；逐项重算后报告，绝不写回。
【线程模型与不变量】固定顺序、逐步唯一进程、禁止重复或缺失产物。MSL 翻译不算 Apple 原生编译。
【安全修改指南（供人类与轻量 AI 阅读）】对照 test_zenith_cold.py，破坏任一原件后重放必须失败。
"""
from hashlib import file_digest
import json
from pathlib import Path
import struct
import zipfile

from zenith_cold_inputs import check_table, confirm, external_inputs, original, recipe, require
from zenith_cold_plan import plan
from zenith_cold_run import toolchain
from zenith_stock_rollback import unique


def invalid_number(value):
    raise ValueError("nonfinite JSON " + value)


def claim(path):
    require(path.resolve(strict=True) == path, "linked observation")
    return json.loads(path.read_bytes(), object_pairs_hook=unique, parse_constant=invalid_number)


def same(one, two):
    """JSON true 与整数 1 不相等；禁止借宿主语言的隐式数值转换蒙混。"""
    return json.dumps(one, sort_keys=True, allow_nan=False) == json.dumps(two, sort_keys=True, allow_nan=False)


def sources(work, data, roots):
    cold = work / "cold"
    archive = work / "source-rehearsal.zip"
    copied = cold / archive.name
    require(same(original(archive), data["archive"]), "local archive")
    require(same(original(copied), data["archive"]), "copied archive")
    index = work / "inputs.json"
    require(same(original(index), data["inputs"]), "frozen manifest")
    files = claim(index)
    require(set(files) == {"code", "external"}, "input groups")
    confirm(cold / "input", recipe(roots), files["code"])
    confirm(cold / "input", external_inputs(roots["server"]), files["external"])
    with zipfile.ZipFile(copied) as bundle:
        check_table(bundle, files["code"])
        for name, record in files["code"].items():
            with bundle.open(name) as entry:
                require(file_digest(entry, "sha256").hexdigest() == record["sha256"], "member digest")
    return files


def observation(row, step, last, seen):
    require(type(row["pid"]) is int and row["pid"] > 0 and row["pid"] not in seen, "process identity")
    seen.add(row["pid"])
    require(type(row["exit"]) is int and row["exit"] == 0, "unsuccessful step: " + step.label)
    require(list(step.command) == row["command"], "step command")
    start = row["start_ns"]
    end = row["end_ns"]
    require(type(start) is int and type(end) is int and last <= start < end, "time order")
    require(type(row["free_bytes"]) is int and row["free_bytes"] >= 512 * 1024 ** 2, "disk capacity")
    if "available_kib" in row:
        memory = row["available_kib"]
        require(type(memory) is int and memory >= 1536 * 1024, "memory capacity")
    return end


def steps(cold, rows):
    require({s.label for s in plan()} == rows.keys(), "different plan")
    seen = set()
    last = 0
    product = {}
    for step in plan():
        log = cold / "logs" / step.label
        row = rows[step.label]
        last = observation(row, step, last, seen)
        require(same(claim(Path(str(log) + ".json")), row), "command report")
        require(same(original(Path(str(log) + ".out")), row["stdout"]), "stdout drift")
        require(same(original(Path(str(log) + ".err")), row["stderr"]), "stderr drift")
        require(("product" in row) == bool(step.output), "wrong output role")
        if step.output:
            path = cold / "compiled" / step.output
            require(same(original(path), row["product"]) and row["product"]["size"] > 0, "product drift")
            require(path not in product.values(), "reused destination")
            product[step.label] = path
    return product


def classes(jar, files):
    java = "server/server-source/src/main/java/"
    assets = "server/server-source/src/main/resources/"
    required = {p[len(java):-5] + ".class" for p in files["code"] if p.startswith(java)}
    with zipfile.ZipFile(jar) as archive:
        names = archive.namelist()
        require(len(set(names)) == len(names) and required <= set(names), "missing/duplicate JAR class")
        require(archive.testzip() is None, "JAR CRC")
        main = b"Main-Class: org.jfzr.ServerEntry"
        require(main in archive.read("META-INF/MANIFEST.MF").splitlines(), "entrypoint")
        for name in required:
            with archive.open(name) as entry:
                require(entry.read(8) == bytes.fromhex("cafebabe00000041"), "not Java 21")
        for name, record in files["external"].items():
            if name.startswith(assets):
                with archive.open(name[len(assets):]) as entry:
                    require(file_digest(entry, "sha256").hexdigest() == record["sha256"], "resource drift")
    return len(required)


def native(cold, products):
    declarations = cold / "input/client/engine_physics_next/zenith_bridge.def"
    expected = declarations.read_text(encoding="utf-8").split("\nEXPORTS\n", 1)[1].split()
    require(expected and len(set(expected)) == len(expected), "bridge declaration")
    exports = (cold / "logs/native.exports.out").read_text(encoding="utf-8")
    public = {line.split()[-1] for line in exports.splitlines() if " T kpu_" in line}
    require(set(expected) <= public, "incomplete native API")
    with products["native"].open("rb") as library:
        require(library.read(6) == b"\x7fELF\x02\x01", "native image")
    review = claim(cold / "logs/pe.review.out")
    require(set(review) == {"bridge", "launcher", "gm"}, "PE inventory")
    require(review["bridge"]["native_exports"] == sorted(expected), "PE exports differ")
    for name, row in review.items():
        wanted = [4, 0]
        if name == "bridge":
            wanted = [5, 1]
        require(row["x86"] is True and row["post_xp_imports"] == [], "PE target")
        require(same(row["system"], wanted) and same(row["subsystem"], wanted), "PE level")
        require(row["sha256"] == original(products[name])["sha256"], "wrong PE artifact")
    return len(expected)


def shader(name, file):
    data = file.read_bytes()
    group, entry = name.split(".", 1)
    if group == "dxil":
        require(len(data) > 32 and data[:4] == b"DXBC" and b"DXIL" in data, "DXIL container")
        require(struct.unpack_from("<I", data, 24)[0] == len(data), "truncated DXIL")
    if group == "spirv":
        require(len(data) > 20 and len(data) % 4 == 0 and data[:4] == b"\x03\x02\x23\x07", "SPIR-V")
    if group == "msl":
        require(("#include <metal_stdlib>" in data.decode()) and entry + "(" in data.decode(), "MSL")
    if group in {"essl", "mobile"}:
        version = b"#version 300 es"
        if entry == "OpticsMain":
            version = b"#version 310 es"
        require(data.startswith(version + b"\n") and b"void main(" in data, "GLSL ES profile")


def review(work, roots):
    data = claim(work / "rehearsal.json")
    require(data["kind"] == "p14-compile-rehearsal-v1", "wrong observation")
    require(data["formal_acceptance"] is False and data["failed_or_blocked"] == [], "not a clean rehearsal")
    require(same(data["compilers"], toolchain()), "different toolchain")
    files = sources(work, data, roots)
    cold = work / "cold"
    artifacts = steps(cold, data["steps"])
    for name, path in artifacts.items():
        if "." in name:
            shader(name, path)
    return {
        "source_count": len(files["code"]), "external_count": len(files["external"]),
        "processes": len(data["steps"]), "products": len(artifacts),
        "java_top_level": classes(artifacts["server"], files),
        "bridge_exports": native(cold, artifacts), "formal_acceptance": False,
    }
