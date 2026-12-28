"""【模块职责】从业主原版总纲自动定位 146 条门禁与 15 条算子约束；仅输出行号和摘要。
【上游入口与下游输出】命令行读取用户指定的只读规范；只对正文条目计数，不将旧版概述当成标准。
【线程模型与不变量】只处理固定摘要的 UTF-8 正文，各项必须唯一，不允许重复、漏项或大小写替换。
【安全修改指南（供人类与轻量 AI 阅读）】规范变更时独立核对全文与索引；禁止把缺失标准映射为成功。
"""
from hashlib import sha256
import re

from zenith_cold_inputs import require
from zenith_stock_rollback import seal


ORIGINAL = "506a74e185fa440d6d773b90c165987feb1d623c9c9b79774b8d24853368423d"
INDEX = "8d3da110c3d468ad5a416fd7ed5f514d763a23a7c5aefd74b198a1e0bb844a94"
REVISED = "3ec5e86b57db04a7ab035293650b2187aca7fb06e6d2ba3a5cf64adee8021d16"
REVISED_INDEX = "90d54380db9eb48db03f3ab9f1544c86253de0857046cfa34cdd24ceecfff05b"
EDITIONS = {ORIGINAL: INDEX, REVISED: REVISED_INDEX}
GATES = tuple(f"GV-{i:02d}" for i in range(1, 147))
OPERATORS = tuple(f"EO-{i:02d}" for i in range(1, 16))
ALL = GATES + OPERATORS
START = re.compile(r"^\d+\. \*\*\x60EO-")


def operator_end(lines, start):
    end = start
    while end < len(lines):
        if START.match(lines[end]) or lines[end].startswith("---"):
            break
        end += 1
    while not lines[end - 1].strip():
        end -= 1
    return end


def entries(lines):
    for number, text in enumerate(lines, 1):
        if text.startswith("- \x60GV-"):
            last = number
        elif START.match(text):
            last = operator_end(lines, number)
        else:
            continue
        key = text.split("\x60")[1]
        value = "\n".join(lines[number - 1:last]).encode("utf-8")
        yield key, {"first": number, "last": last, "sha256": sha256(value).hexdigest()}


def authentic(records, expected=None):
    require(set(ALL) == records.keys(), "expected 146 GV and 15 EO")
    permitted = EDITIONS.values()
    if expected is not None:
        require(expected in permitted, "unknown requirements index")
        permitted = (expected,)
    require(seal(records) in permitted, "requirements do not match approved contract")
    return records


def challenge_payload(context, index, code, cold_key, purpose):
    return {
        "purpose": purpose,
        "source": context.source,
        "cold": context.proof[cold_key],
        "contract": authentic(context.read(index))[code]["sha256"],
    }


def read_catalog(path):
    raw = path.read_bytes()
    original = sha256(raw).hexdigest()
    require(original in EDITIONS, "different requirements document")
    rows = list(entries(raw.decode("utf-8-sig").splitlines()))
    require(tuple(key for key, value in rows) == ALL, "missing or duplicated rows")
    index = EDITIONS[original]
    return {"original": original, "index": index, "rows": authentic(dict(rows), index)}


def catalog(path):
    return read_catalog(path)["rows"]
