# 【模块职责】从两张动作表独立校验同所有者和首字段的明确重合。
# 【上游入口与下游输出】核实 DBList 的共同来源，再输出命令同对、缺失和歧义计数。
# 【线程模型与不变量】只读单线程；同行哈希一致不足以证明跨表同对或命令行为。
# 【安全修改指南（供人类与轻量 AI 阅读）】验证同键异字和错误来源；缺项不做模糊匹配。
from argparse import ArgumentParser
from collections import Counter
from contextlib import closing
from pathlib import Path
import json
import xml.etree.ElementTree as ET

from zenith_sdb_gate import identity, need, open_static, sha, sdbm, safe_output


ACTION_QUERY = "SELECT Hash,SerializedBinary,ClassId FROM ActionList WHERE Hash=?"
COMMAND_QUERY = ("SELECT Hash,SerializedBinary,ClassId FROM ActionCommandList "
                 "ORDER BY Hash")
MANIFEST_LIMIT = 4 * 1024 * 1024


def xml_file(path):
    need(path.is_file() and not path.is_symlink(), "Expected an ordinary static XML file")
    with path.open("rb") as file:
        raw = file.read(MANIFEST_LIMIT + 1)
    need(len(raw) <= MANIFEST_LIMIT, "Manifest exceeds size bound")
    if raw.startswith((b"\xff\xfe", b"\xfe\xff")):
        text = raw.decode("utf-16")
    else:
        text = raw.decode("utf-8-sig")
    need("<!DOCTYPE" not in text and "<!ENTITY" not in text, "Forbidden XML declaration")
    return ET.fromstring(text)


def shared_manifest(source):
    paths = xml_file(source / "DBList.xml").findall("DatabaseList")
    need(len(paths) == 1, "Expected one database-list declaration")
    for kind in ("ActionListFilePath", "ActionCommandListFilePath"):
        nodes = paths[0].findall(kind)
        need(len(nodes) == 1 and nodes[0].get("value") == "/Database/ActionList.xml",
             "The two datasets do not declare the expected common source")
    manifest = source / "ActionList.xml"
    lists = xml_file(manifest).findall("ActionList")
    need(len(lists) == 1, "Expected one ActionList manifest")
    values = [row.get("value", "") for row in lists[0].findall("item")]
    return {value.split("|", 1)[1] for value in values if value.count("|") == 1}


def row_identity(row):
    _, blob, owner = row
    need(type(owner) is str and owner and "\x00" not in owner, "Invalid declared ClassId")
    prefix, _ = identity(blob, allow_empty=True)
    return owner, prefix


def witness(command, action):
    pair = row_identity(command)
    if command[0] != sdbm("".join(pair)):
        return "command_key_mismatch"
    if action is None:
        return "no_action_exact_pair"
    if row_identity(action) != pair:
        return "different_action_same_key"
    return "exact_pair"


def scan(action, command, aliases):
    counts = Counter()
    for row in command.execute(COMMAND_QUERY):
        key = row[0]
        try:
            result = witness(row, action.execute(ACTION_QUERY, (key,)).fetchone())
        except (ValueError, TypeError):
            result = "invalid_identity"
        owner = row[2]
        counts[result] += 1
        if owner in aliases:
            counts[result + "_with_xml_owner_alias"] += 1
        counts["rows"] += 1
    return counts


def run(static, xml_root):
    need(not (static / "Sdb").is_symlink(), "Static Sdb must not be a symlink")
    names = ("ActionList.db", "ActionCommandList.db")
    sources = {name: static / "Sdb" / name for name in names}
    sources.update({name: xml_root / name for name in ("DBList.xml", "ActionList.xml")})
    need(all(path.is_file() and not path.is_symlink() for path in sources.values()),
         "Expected direct static input files")
    before = {name: sha(path) for name, path in sources.items()}
    aliases = shared_manifest(xml_root)
    with closing(open_static(sources[names[0]])) as action:
        with closing(open_static(sources[names[1]])) as command:
            counts = scan(action, command, aliases)
    need(before == {name: sha(path) for name, path in sources.items()}, "Static source changed")
    return {"counts": counts, "source_sha256": before, "declared_xml_owner_aliases": len(aliases),
            "scope": "Exact cross-table identity only. No body/command behavior verification."}


def main():
    parser = ArgumentParser(description="Read-only ActionCommandList cross-table identity witness")
    parser.add_argument("--static-root", type=Path, required=True)
    parser.add_argument("--xml-root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    safe_output(args.static_root, args.output)
    safe_output(args.xml_root, args.output)
    result = run(args.static_root, args.xml_root)
    with args.output.open("x", encoding="utf-8") as target:
        json.dump(result, target, indent=2, sort_keys=True)
        target.write("\n")
    faults = ("command_key_mismatch", "different_action_same_key", "invalid_identity")
    return int(any(result["counts"][kind] for kind in faults))


if __name__ == "__main__":
    raise SystemExit(main())
