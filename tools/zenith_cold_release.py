"""【模块职责】核验第九锁的实体替换包、洁净编译轨迹与 161 条逐项原始观测。
【上游入口与下游输出】接收同一轮双仓、证据清单和其余九锁的重算结果。只读，不解包或执行证据。
【线程模型与不变量】演练包永不可冒充正式包；源码、二进制及时间边界都必须指向同一轮。
【安全修改指南（供人类与轻量 AI 阅读）】验证顺序：包内成员、实际编译、行级证据、域级复核。
"""
from hashlib import file_digest
import stat
import zipfile

from zenith_cold_audit import classes, native, same, shader, steps
from zenith_cold_book import GATES, OPERATORS
from zenith_cold_inputs import confirm, external_inputs, manifest, original, recipe, require
from zenith_cold_matrix import matrix
from zenith_cold_plan import plan
from zenith_cold_run import toolchain
from zenith_stock_rollback import relative


NAME = "kritika_p14_zenith_replacement_bundle.zip"
DRIVER = "VERIFY_ZENITH_DELIVERY.py"
FORMAT = "zenith-final-cold-receipt-v1"


def cold_trace(data, build_start):
    require(data["before"] == [] and data["after_copy"] == [NAME], "workspace was occupied")
    order = ("pid", "started_ns", "copied_ns", "extracted_ns")
    require(all(type(data[k]) is int and data[k] > 0 for k in order), "invalid cold clock")
    require(data["started_ns"] < data["copied_ns"] < data["extracted_ns"] <= build_start, "cold order")


def archive_members(archive, expected):
    names = set()
    for info in archive.infolist():
        name = info.filename
        key = relative(name)
        require(key not in names and name == info.orig_filename, "duplicate or invalid archive item")
        names.add(key)
        require(stat.S_ISREG(info.external_attr >> 16), "requires regular files")
        require(info.file_size == expected[name]["size"], "size differs from external inventory")
        with archive.open(info) as stream:
            require(file_digest(stream, "sha256").hexdigest() == expected[name]["sha256"], "archive content")
    require(len(names) == len(expected), "bundle differs from inventory")


def required_members(context, code):
    expected = {"ZenithSource/" + name: value for name, value in code.items()}
    expected[DRIVER] = original(context.roots["server"] / "tools" / DRIVER)
    payload = context.read("clean/payload.json")
    require(payload and all(k.startswith("ZenithTools/") for k in payload), "empty or out of scope")
    for name, value in payload.items():
        require(same(value, original(context.bound("clean/unpacked/" + name))), "payload drift")
    return expected | payload


def compare_bundle(context, files, fingerprint):
    package = context.bound("clean/" + NAME)
    restored = context.bound("clean/cold/" + NAME)
    require(same(original(package), fingerprint), "archive identity")
    require(not package.samefile(restored) and same(original(restored), fingerprint), "independent copy")
    expected = required_members(context, files)
    for name, value in expected.items():
        path = context.bound("clean/unpacked/" + name)
        require(same(original(path), value), "extraction drift")
    with zipfile.ZipFile(restored) as bundle:
        archive_members(bundle, expected)


def verify_sources(context, data):
    files = recipe(context.roots)
    local = external_inputs(context.roots["server"])
    code = manifest(files)
    deps = manifest(local)
    inputs = context.base / "clean/cold/input"
    require(same(data["inputs"], {"code": code, "external": deps}), "source declaration")
    compare_bundle(context, code, data["archive"])
    confirm(inputs, files, code)
    confirm(inputs, local, deps)
    return {"code": code, "external": deps}


def rebuild(context, data, files):
    require(same(data["compilers"], toolchain()), "different toolchain")
    for step in plan():
        for suffix in (".out", ".err", ".json"):
            context.bound("clean/cold/logs/" + step.label + suffix)
        if step.output:
            context.bound("clean/cold/compiled/" + step.output)
    cold = context.base / "clean/cold"
    artifacts = steps(cold, data["steps"])
    for name, path in artifacts.items():
        if "." in name:
            shader(name, path)
    return {
        "products": len(artifacts), "checks": len(data["steps"]),
        "java_sources": classes(artifacts["server"], files), "bridge_exports": native(cold, artifacts),
    }


def release(data, context):
    require(context is not None, "no raw cold evidence")
    require(data["format"] == FORMAT, "different evidence type")
    require(set(data["checks"]) == set(GATES + OPERATORS), "need all 146 + 15 checks")
    key = "clean/build.json"
    build = context.read(key)
    require(context.proof[key] == data["build"], "unrelated build")
    require(build["format"] == "replacement-cold-v1", "not a replacement bundle")
    require(same(build["source"], context.source), "unrelated compilation")
    cold_trace(context.read("clean/isolation.json"), build["steps"]["server"]["start_ns"])
    inputs = verify_sources(context, build)
    rebuilt = rebuild(context, build, inputs)
    measured, failed = matrix(data["checks"], context, data["build"])
    counts = {"GV": len(set(measured) & set(GATES)), "EO": len(set(measured) & set(OPERATORS))}
    return {"passed": not failed, "rebuilt": rebuilt, "measured": counts, "failed": failed}
