"""【模块职责】把十类属性回执重新关联到同一轮源指纹与真实交叉检验；门禁入口不能执行证据中的代码。
【上游入口与下游输出】由实验驱动器生成索引，再由十锁读取原件重算；单项缺失、文件外借或摘要漂移即失败。
【线程模型与不变量】无网络、无子进程，不读取真实存档。只复核当轮受限试验目录的固定文件。
【安全修改指南（供人类与轻量 AI 阅读）】先测正例，再篡改种子、回滚、指纹和计时；不能用人为通过标志。
"""
import re
import sqlite3
import struct

from zenith_property_data import Evidence, decode, freeze, require, sha
from zenith_property_finance import economic_cases
from zenith_property_physics import arena, slices, touch
from zenith_property_strikes import damage
from zenith_records import PROPERTIES, categories, invariants, verdict


def validate_processes(evidence, plan):
    plan_hash = sha(freeze(plan).encode("utf-8"))
    reports = {
        "impact": "result.json", "prices": "receipt.json", "arena": "receipt.json",
        "touch": "receipt.json", "slice": "receipt.json", "finance": "verified.json",
    }
    exits = {}
    for stage, filename in reports.items():
        report = evidence.read(f"process/{stage}/status.json")
        require(report["phase"] == stage and report["plan_sha256"] == plan_hash, "detached process")
        require(report["pid"] > 0 and report["disk"] >= 1024 ** 3, "invalid run metadata")
        require(report["code"] == 0 or (stage == "slice" and report["code"] == 1), "unsuccessful process")
        evidence.raw(f"{stage}/{filename}", report["report_sha256"])
        exits[stage] = report["code"]
    return exits


def reconstruct(root, source):
    evidence = Evidence(root)
    plan = evidence.read("inputs.json")
    require(plan["source"] == source, "source mismatch before suites")
    inputs = plan["inputs"]
    for item in ("jar", "catalogue", "library", "selection", "android", "legacy", "lua"):
        require(re.fullmatch("[0-9a-f]{64}", inputs[item]), "missing input hash: " + item)
    exits = validate_processes(evidence, plan)
    data = arena(evidence)
    data["touch"] = touch(evidence, inputs["library"])
    data["slice"] = slices(evidence)
    require(exits["slice"] == data["slice"]["timing_exit"], "process and slice report disagree")
    data["damage"] = damage(evidence, inputs["jar"])
    data.update(economic_cases(evidence, inputs))
    require(set(data) == set(PROPERTIES), "unclassified property")
    require(categories(data, PROPERTIES, invariants)["passed"], "recalculated property rejected")
    return dict(source=source, proof=evidence.proof, data=data)


def assess(root, source):
    try:
        path = root / "properties.json"
        require(path.is_file() and not path.is_symlink(), "missing local properties.json")
        require(path.stat().st_size < 32 * 1024 * 1024, "oversized property index")
        saved = path.read_bytes()
        index = decode(saved)
        require(index["source"] == source and index["proof"], "invalid property index")
        rebuilt = reconstruct(root, source)
        require(freeze(index) == freeze(rebuilt), "raw traces and property index disagree")
        require(path.read_bytes() == saved, "property index changed while verifying")
        report = categories(rebuilt["data"], PROPERTIES, invariants)
        report["raw_files"] = len(rebuilt["proof"])
        report["slice_latency_separately"] = rebuilt["data"]["slice"]["timing_exit"]
        return report
    except (ValueError, OSError, TypeError, LookupError, AttributeError, sqlite3.Error, struct.error,
            ArithmeticError, RecursionError) as exc:
        return verdict(False, record="properties.json", reason=f"{type(exc).__name__}: {exc}")
