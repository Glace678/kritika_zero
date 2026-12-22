# 【职责】从游戏注册清单、独立静态库和现有明文表读取任务与道具的确切来源。
# 【输入输出】只读 DBList、ItemList、QuestList、ItemInfo、Quest、quest_rule_definition。
# 【不变量】实际注册、准确文件名、唯一大小写候选和未注册定义不可混同；不读取角色表。
# 【修改指南】变更条目类型或根记录语义时先更新独立夹具，再核对真实目录和库。
from collections import defaultdict
from contextlib import closing
from pathlib import Path, PurePosixPath
import sqlite3
from xml.etree import ElementTree as XML


def open_static(path):
    uri = path.resolve(strict=True).as_uri() + "?mode=ro&immutable=1"
    connection = sqlite3.connect(uri, uri=True)
    connection.execute("PRAGMA query_only=ON")
    connection.execute("PRAGMA trusted_schema=OFF")
    connection.execute("PRAGMA temp_store=MEMORY")
    return closing(connection)


def registration(database, group, pointer):
    manifest = XML.parse(database / "DBList.xml").find("DatabaseList/" + pointer)
    expected = "/Database/" + group + ".xml"
    if manifest is None or manifest.get("value") != expected:
        raise ValueError(f"DBList does not register {expected}")
    links = XML.parse(database / (group + ".xml")).find(group)
    if links is None:
        raise ValueError(f"missing {group} block")
    result = set()
    for entry in links:
        source = entry.get("value", "")
        if entry.tag != "item" or entry.get("type") != "resource":
            raise ValueError(f"unexpected {group} node")
        if not source.startswith("/Database/"):
            raise ValueError(f"invalid {group} source")
        path = PurePosixPath(source.removeprefix("/Database/"))
        if path.is_absolute() or ".." in path.parts or path.suffix.casefold() != ".xml":
            raise ValueError(f"invalid {group} path")
        result.add(path.as_posix())
    return result


def registered_xml(root, sources):
    names = defaultdict(list)
    for path in root.rglob("*"):
        if path.suffix.casefold() != ".xml" or path.is_symlink() or not path.is_file():
            continue
        relative = path.relative_to(root).as_posix()
        names[relative.casefold()].append(relative)
    found = {}
    unavailable = []
    for declared in sorted(sources):
        candidates = names[declared.casefold()]
        if declared in candidates:
            found[declared] = (declared, "exact")
        elif len(candidates) == 1:
            found[declared] = (candidates[0], "case_only")
        else:
            unavailable.append(declared)
    return found, unavailable


def ids_in_item_xml(path, required):
    # Control memory on large tables; only direct /allm/Items/item rows can supply an ID.
    stack = []
    found = set()
    for event, element in XML.iterparse(path, events=("start", "end")):
        if event == "start":
            stack.append(element)
            continue
        if len(stack) == 3 and stack[0].tag == "allm" and stack[1].tag == "Items":
            identifier = item_identifier(element)
            if identifier in required:
                found.add(identifier)
            stack[1].remove(element)
        stack.pop()
    return found


def item_identifier(node):
    if node.tag != "item" or node.get("type") not in {"Apple::ItemInfo", "Apple::Sdb::ItemInfo"}:
        return None
    identifier = node.find("Id")
    if identifier is not None and identifier.get("type") == "wstring":
        return identifier.get("value")
    return None


def loose_items(root, sources, required):
    found, unavailable = registered_xml(root, sources)
    evidence = {"exact": defaultdict(set), "case_only": defaultdict(set)}
    malformed = {}
    for declared, (actual, tier) in found.items():
        try:
            identifiers = ids_in_item_xml(root / actual, required)
        except XML.ParseError as problem:
            malformed[actual] = list(problem.position)
            continue
        for identifier in identifiers:
            evidence[tier][identifier].add(declared)
    return evidence, {"matched": len(found), "absent_or_ambiguous": unavailable, "malformed": malformed}


def db_items(connection, sources, required):
    sql = """SELECT src_file, Id FROM ItemInfo
             WHERE _parent_type='' AND _parent_row_id='0' AND Id IS NOT NULL"""
    found = defaultdict(set)
    for source, identifier in connection.execute(sql):
        if source in sources and identifier in required:
            found[identifier].add(source)
    return found


def required_graph(connection, active_sources):
    graph = {}
    needs = defaultdict(list)
    origins = set()
    sql = "SELECT quest_id, source, definition_xml FROM quest_rule_definition ORDER BY quest_id"
    for quest, source, definition in connection.execute(sql):
        if source not in active_sources or quest in graph:
            raise ValueError("unexpected or duplicate active quest definition")
        rule = XML.fromstring(definition)
        if rule.get("type") != "Apple::StaticDatabase::Quest" or child_value(rule, "Id") != quest:
            raise ValueError("static quest identity mismatch")
        origins.add(source)
        graph[quest] = requirements(rule)
        for pair in rule.findall("CompleteCondition/Items/item"):
            identifier = child_value(pair, "key")
            quantity = int(child_value(pair, "value"))
            needs[identifier].append((quest, quantity))
    return graph, needs, origins


def child_value(node, tag):
    child = node.find(tag)
    if child is None or not child.get("value"):
        raise ValueError(f"missing required {tag} on {node.tag}")
    return child.attrib["value"]


def requirements(rule):
    def predecessors(tag):
        return {node.attrib["value"] for node in rule.findall(f"AcceptCondition/{tag}/item")}
    return predecessors("PrecedingQuests"), predecessors("PrecedingQuestsTypeOr")
