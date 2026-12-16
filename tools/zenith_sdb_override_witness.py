# 【模块职责】逐字段还原动作替换表，交叉核对所有者、来源指令与目标动作的真实身份。
# 【上游入口与下游输出】读取静态库与 DBList 声明，独立输出候选关系，不能计为可用动作。
# 【线程模型与不变量】单进程只读；同哈希异字、注释、来源歧义、缺失目标不得冒充有效引用。
# 【安全修改指南（供人类与轻量 AI 阅读）】扩展格式前先核对独立声明与负例；保留未知业务键。

from argparse import ArgumentParser
from contextlib import ExitStack
from pathlib import Path
import json

from zenith_sdb_action_witness import ACTION_QUERY, row_identity, shared_manifest, xml_file
from zenith_sdb_command import CommandBody, read_command
from zenith_sdb_gate import need, open_static, safe_output, sdbm, sha


COMMAND_QUERY = "SELECT Hash,SerializedBinary,ClassId FROM ActionCommandList WHERE Hash=?"
OVERRIDE_QUERY = "SELECT Hash,SerializedBinary FROM OverrideCommandList ORDER BY Hash"
NAMES = ("ActionList", "ActionCommandList", "OverrideCommandList")


def decode(blob):
    record = CommandBody(blob)
    tag = record.word()
    count = record.size()
    need(tag and 0 < count <= (len(blob) - record.pos) // 16, "Invalid override header")
    bindings = {}
    for _ in range(count):
        source = record.word()
        destination = record.word()
        need(source and destination, "Incomplete override")
        need(source not in bindings, "Ambiguous source action")
        bindings[source] = destination
    record.finish()
    return tag, bindings, record.pos


def manifest(xml):
    aliases = shared_manifest(xml)
    roots = xml_file(xml / "DBList.xml").findall("DatabaseList")
    declared = roots[0].findall("OverrideCommandListFilePath")
    need(len(declared) == 1 and declared[0].get("value") == "/Database/ActionList.xml",
         "Override dataset does not declare the action manifest")
    paths = {}
    entries = xml_file(xml / "ActionList.xml").find("ActionList")
    for node in entries.findall("item"):
        value = node.get("value", "")
        if "|" not in value:
            continue
        need(node.get("type") == "resource" and value.count("|") == 1, "Invalid alias declaration")
        resource, owner = value.split("|")
        path = resource.removeprefix("/Database/")
        need(path != resource and path.startswith("Action/") and path.endswith(".xml"), "Invalid action path")
        need("\\" not in path and not {"", ".", ".."}.intersection(path.split("/")), "Unsafe resource path")
        need(owner and owner not in paths, "Repeated or missing owner")
        paths[owner] = xml / path
    need(paths and set(paths) == aliases, "Alias sets disagree")
    return paths


def exact_pair(action, commands, owner, name):
    key = sdbm(owner + name)
    left = action.execute(ACTION_QUERY, (key,)).fetchone()
    right = commands.execute(COMMAND_QUERY, (key,)).fetchone()
    pair = owner, name
    if left is not None:
        need(row_identity(left) == pair, "Action owner or name mismatch")
    if right is not None:
        decoded, _ = read_command(right[1])
        need((right[2], decoded) == pair, "Command owner or name mismatch")
    return int(left is not None), int(right is not None)


def coverage(action, commands, owner, names):
    matched = [exact_pair(action, commands, owner, name) for name in sorted(names)]
    return dict(names=len(matched), action=sum(left for left, _ in matched),
                command=sum(right for _, right in matched), both=matched.count((1, 1)))


def row(db, paths, key, blob):
    action, commands, _ = db
    tag, bindings, used = decode(blob)
    declared = sorted(owner for owner in paths if sdbm(owner + tag) == key)
    counts = dict(pairs=len(bindings), destinations=len(set(bindings.values())), payload_bytes=used,
                  capacity_bytes=len(blob), alias_matches=len(declared))
    if len(declared) != 1:
        return counts
    owner = declared[0]
    originals = coverage(action, commands, owner, bindings)
    replacements = coverage(action, commands, owner, set(bindings.values()))
    available = paths[owner].is_file() and paths[owner].resolve() == paths[owner].absolute()
    owner_candidates = [alias for alias in paths
                        if coverage(action, commands, alias, bindings)["both"] == len(bindings)]
    counts.update(originals=originals, replacements=replacements, alias_xml_present=available,
                  complete_source_sets=len(owner_candidates), owner_has_all_sources=owner in owner_candidates)
    return counts


def run(static, xml):
    root = static / "Sdb"
    need(not root.is_symlink(), "Static root must be ordinary")
    sources = [root / (name + ".db") for name in NAMES] + [xml / "DBList.xml", xml / "ActionList.xml"]
    need(all(path.is_file() and not path.is_symlink() for path in sources), "Missing static inputs")
    before = {p.name: sha(p) for p in sources}
    paths = manifest(xml)
    with ExitStack() as stack:
        db = []
        for path in sources[:3]:
            conn = open_static(path)
            stack.callback(conn.close)
            db.append(conn)
        records = [row(db, paths, key, blob) for key, blob in db[2].execute(OVERRIDE_QUERY)]
    need(records, "No override rows")
    need(before == {p.name: sha(p) for p in sources}, "Static source changed")
    return dict(source_sha256=before, alias_count=len(paths), records=records,
                formal_acceptance=False, scope="Field round trip and owner candidates, not command activation")


def main():
    parser = ArgumentParser(description="Audit static action override candidates")
    parser.add_argument("--static-root", type=Path, required=True)
    parser.add_argument("--xml-root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    for root in (args.xml_root, args.static_root):
        safe_output(root, args.output)
    result = run(args.static_root, args.xml_root)
    with args.output.open("x", encoding="utf-8") as dest:
        json.dump(result, dest, sort_keys=True, indent=2)
        dest.write("\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
