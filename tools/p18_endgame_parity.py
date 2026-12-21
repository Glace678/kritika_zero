"""【模块职责】独立比对终局拆分前后的非私有入口、完整串常量、多处出现的十六进制常量。
【上下游】明确的服务端 Git 提交和本次列出的领域源文件；输出含比较份数、摘要和差集的 JSON。
【不变量】不启动服务端，不运行报文；统计串常量不能代替角色存档或奖励逻辑的实测。
【修改指南】原始合并的相邻 Java 字面量按值计数，不用整文件字符数或方法名宣告等价。
"""

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import subprocess
from tree_sitter import Language, Parser
import tree_sitter_java

ROOT = "server-source/src/main/java/org/jfzr/feature"
BEFORE = ("Phase9Endgame", "Phase9Expansion")
AFTER = BEFORE + (
    "Phase9CollectionActivities",
    "Phase9ForceActivities",
    "Phase9HomesteadActivities",
    "Phase9MarketActivities",
    "Phase9WirePetGarden",
    "Phase9WireTown",
    "Phase9WireEquipmentCollections",
    "Phase9WireSoulInventory",
    "Phase9WireCardCollection",
)
P = Parser(Language(tree_sitter_java.language()))


def s(n):
    return n.text.decode() if n else ""


def literal(node):
    if node.type == "string_literal":
        return json.loads(s(node))
    if node.type != "binary_expression" or s(node.child_by_field_name("operator")) != "+":
        return None
    a = literal(node.child_by_field_name("left"))
    b = literal(node.child_by_field_name("right"))
    if a is not None and b is not None:
        return a + b
    return None


def values(node, strings, hexes):
    value = literal(node)
    if value is not None:
        strings[value] += 1
        return
    if node.type == "hex_integer_literal":
        hexes[int(s(node).rstrip("lL").replace("_", ""), 16)] += 1
    for child in node.named_children:
        values(child, strings, hexes)


def signatures(owner):
    out = set()
    for n in owner.named_children:
        if n.type not in ("method_declaration", "constructor_declaration"):
            continue
        m = next((s(c).split() for c in n.named_children if c.type == "modifiers"), [])
        if "private" in m:
            continue
        p = n.child_by_field_name("parameters")
        args = ",".join(s(a.child_by_field_name("type")) for a in p.named_children)
        rt = s(n.child_by_field_name("type")) or "<init>"
        name = s(n.child_by_field_name("name"))
        public = "public" if "public" in m else "package"
        out.add(f"{public}:{'static' in m}:{rt}:{name}({args})")
    return out


def observe(sources):
    strings, hexes, api = Counter(), Counter(), {}
    for name, src in sources.items():
        root = P.parse(src).root_node
        if root.has_error:
            raise ValueError("invalid Java: " + name)
        values(root, strings, hexes)
        cl = next(c for c in root.named_children if c.type == "class_declaration")
        api[name] = signatures(cl.child_by_field_name("body"))
    return strings, hexes, api


def checksum(items):
    data = json.dumps(sorted(items.items()), ensure_ascii=False, separators=(",", ":")).encode()
    return hashlib.sha256(data).hexdigest()


def measure(root, revision):
    if not re.fullmatch("[a-f0-9]{40}", revision):
        raise ValueError("a full Git commit is required")
    old = {}
    for n in BEFORE:
        spec = f"{revision}:{ROOT}/{n}.java"
        old[n] = subprocess.check_output(["git", "-C", str(root), "show", spec])
    new = {n: (root / ROOT / (n + ".java")).read_bytes() for n in AFTER}
    a, h, api = observe(old)
    b, j, current = observe(new)
    missing = {n: sorted(v - current[n]) for n, v in api.items()}
    result = {
        "baseline": revision,
        "before_lines": {k: len(v.splitlines()) for k, v in old.items()},
        "after_lines": {k: len(v.splitlines()) for k, v in new.items()},
        "constant_strings": sum(a.values()),
        "constant_string_values": len(a),
        "all_string_multisets_match": a == b,
        "string_multiset_sha256": checksum(a),
        "hex_literals": sum(h.values()),
        "distinct_hex_literals": len(h),
        "all_hex_multisets_match": h == j,
        "hex_multiset_sha256": checksum(h),
        "existing_method_or_constructor_signatures": {k: len(v) for k, v in api.items()},
        "missing_existing_signatures": missing,
    }
    if a != b or h != j or any(missing.values()):
        raise ValueError(
            "domain reconstruction differs: " + str((a - b, b - a, h - j, j - h, missing))[:900]
        )
    return result


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--server", type=Path, required=True)
    p.add_argument("--baseline", required=True)
    args = p.parse_args()
    print(json.dumps(measure(args.server, args.baseline), ensure_ascii=False, indent=2))
