"""【模块职责】把 EO-09 的独立双射复核绑定到本期只读归档目录和确切的逻辑键集合。
【上游入口与下游输出】仅接收私有清单及其索引证物，返回去原始路径的结果；不接受自报通过。
【线程模型与不变量】本地串行，不读取归档正文。原始同名项必须阻塞，绝不自动选择其中一份。
【安全修改指南（供人类与轻量 AI 阅读）】更换资料时先核对清单来源；索引证明不能用于推断预热命中或路径时延。
"""
from collections import Counter
import json

from zenith_cold_audit import claim, same
from zenith_cold_chd import assert_nonmembers, bijection
from zenith_cold_inputs import digest, require


INVENTORY = "bf0d3dcc9b9c845b073b4b3a0dfd25191159bb2c25757da32bc7ab270a1f9e28"
CATALOG = "clean/catalogue/inventory.jsonl"
LOCATION = "profiles/index/"
INDEX = LOCATION + "fast_vfs_chd.idx"
NAMES = LOCATION + "keys.txt"
ARCHIVES = LOCATION + "archives.json"
PROOF = LOCATION + "proof.json"
EVIDENCE = (CATALOG, INDEX, NAMES, ARCHIVES, PROOF)
AMBIGUOUS = (0, 0, 0, 65535, 255, 0, 0)


def relative_key(value):
    require(type(value) is str and 1 <= len(value) <= 2048, "invalid logical key")
    key = value.lower().replace("\\", "/")
    require(":" not in key and all(ord(c) >= 32 for c in key), "invalid archive name")
    parts = key.split("/")
    require(all(p and p.strip(" .") == p for p in parts), "invalid logical key component")
    return key


def number(row, field, width):
    value = row[field]
    require(type(value) is int and 0 <= value < (1 << width), "quantity outside range")
    return value


def contents(lines):
    archives = {}
    records = {}
    copies = Counter()
    for i, line in enumerate(lines):
        require(i < 4000000 and len(line) <= 65536, "unbounded catalogue")
        row = json.loads(line)
        key = relative_key(row["path"])
        pair = relative_key(row["pair"])
        require(key.startswith(pair + "/"), "key is not in its declared archive")
        archive = archives.setdefault(pair, len(archives))
        pieces = (number(row, "offset", 63), number(row, "zsize", 32), number(row, "size", 32))
        copies[key] += 1
        if key in records:
            records[key] = AMBIGUOUS
        else:
            records[key] = (*pieces, archive, 254, 0, 0)
    return records, archives, copies


def verify(files, expected):
    raw = files[CATALOG]
    require(digest(raw) == expected, "different archive inventory")
    with raw.open(encoding="utf-8") as stream:
        records, archives, copies = contents(stream)
    require(same(archives, claim(files[ARCHIVES])), "archive mapping changed")
    with files[NAMES].open("rb") as names:
        for key in sorted(records):
            require(names.readline(8194) == key.encode("utf-8") + b"\n", "key set changed")
        require(names.read(1) == b"", "unexpected trailing key")
    index = files[INDEX]
    require(index.stat().st_size <= 160 << 20, "index exceeds memory bound")
    data = index.read_bytes()
    values = bijection(data, records, len(archives))
    order = values.pop("permutation_sha256")
    values.update(catalog_sha256=expected, bytes=index.stat().st_size, archives=len(archives), lookup_only=True)
    values.update(rows=sum(copies.values()), sha256=digest(index), conflicts={k: c for k, c in copies.items() if c > 1})
    require(same(values, claim(files[PROOF])), "independent traversal does not match index report")
    values["conflicts"] = len(values["conflicts"])
    values["permutation_sha256"] = order
    values["nonmembers_rejected"] = assert_nonmembers(data, records)
    return values


def recheck(context):
    files = {name: context.bound(name) for name in EVIDENCE}
    result = verify(files, INVENTORY)
    for name in EVIDENCE:
        require(context.bound(name) == files[name], "changed during proof")
    return result
