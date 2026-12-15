# 【模块职责】交叉核对官方职业、转职任务、导入规则和职业转化物品，区分可创建与可转职的交叠。
# 【上游入口与下游输出】P14_ROOT，只读 Resource/Common/Database、不可变 static-only.db；输出 JSON 证书。
# 【线程模型与不变量】单线程逐键核验原始值，职业大小写别名仅报告，不修改任何角色、任务、类别或规则。
# 【安全修改指南（供人类与轻量 AI 阅读）】导入规则、物品配置和实战是不同证据；不得凭目录记录发放职业。

from collections import Counter
from contextlib import closing
from copy import deepcopy
import json
import os
from pathlib import Path
import sqlite3
from xml.etree import ElementTree

from zenith_combat_catalog import CLASS_FIELDS, Resources, file_hash, require, value


QUEST_FIELDS = ("Id", "AcceptCondition/Classes", "AcceptCondition/Level", "StageIds", "AcceptNpc",
                "CompleteNpc", "CompleteReward/ChangeClass")
ITEM_FIELDS = ("Id", "Type", "Class")


def row(item, fields):
    conflicts = {}
    result = tuple(value(item, key, conflicts) for key in fields)
    require(not conflicts and all(result), "ambiguous or empty source field")
    return result


def promotions(db, xml):
    listed = {path for path, _ in xml.listed("Quest")}
    directory = xml.root / "Quest"
    quests = []
    primary = {}
    scanned = {}
    for path in sorted(directory.glob("*.xml")):
        name = path.relative_to(xml.root).as_posix()
        document = xml.xml(name)
        observed = []
        rows = document.findall("Quests/item")
        for item in rows:
            if item.find("CompleteReward/ChangeClass") is not None:
                fields = row(item, QUEST_FIELDS)
                observed.append(fields)
                if name in listed:
                    require(fields[0] not in primary, "duplicate registered promotion")
                    primary[fields[0]] = fields
        require(len(observed) == len(list(document.iter("ChangeClass"))), "unreviewed change command")
        scanned[name] = dict(registered=name in listed, quests=len(rows), promotions=len(observed))
        quests.extend((name, *fields) for fields in observed)
    require(listed <= set(scanned), "missing registered quest file")
    owners = db.execute("""SELECT src_file,Id,AcceptCondition_Classes,AcceptCondition_Level,StageIds,
                           AcceptNpc,CompleteNpc,CompleteReward_ChangeClass FROM Quest
                           WHERE length(CompleteReward_ChangeClass)>0""")
    require(Counter(owners) == Counter(quests), "XML/Quest transition differs")
    source = db.execute("SELECT quest_id,definition_xml FROM quest_rule_definition ORDER BY quest_id")
    imported = {}
    for key, raw in source:
        if "ChangeClass" not in raw:
            continue
        item = ElementTree.fromstring(raw)
        if item.find("CompleteReward/ChangeClass") is None:
            continue
        fields = row(item, QUEST_FIELDS)
        require(key == fields[0] and key not in imported, "ambiguous quest rule")
        imported[key] = fields
    require(imported == primary, "different imported promotions")
    return list(primary.values()), scanned, len(quests)


def change_items(db, xml):
    name = "Item/ClassChangeItemInfo.xml"
    document = xml.xml(name)
    data = [row(item, ITEM_FIELDS) for item in document.findall("ClassChangeItemInfo/item")]
    sql = db.execute("SELECT Id,Type,Class FROM ClassChangeItemInfo WHERE src_file=?", (name,))
    require(Counter(sql) == Counter(data), "item transition declaration differs")
    return data


def item_map(items, classes):
    normalized = {code.casefold(): code for code in classes}
    require(len(normalized) == len(classes), "ambiguous class aliases")
    by_group = {}
    by_target = {}
    spelling = {}
    for key, kind, members in items:
        require(kind in ("CLASS_TARGET", "CLASS_GROUP"), "unsupported item transition type")
        dest = by_target if kind == "CLASS_TARGET" else by_group
        values = members.split("|")
        require(kind == "CLASS_GROUP" or len(values) == 1, "ambiguous item target")
        for raw in values:
            resolved = normalized.get(raw.casefold())
            require(resolved and resolved not in dest, "unknown or duplicate class item")
            dest[resolved] = key
            if resolved != raw:
                spelling[raw] = resolved
    require(by_target.keys() == by_group.keys(), "item group and target mismatch")
    return by_target, by_group, spelling


def join(classes, transitions, items):
    direct = set()
    entries = {}
    for code, entry in classes.items():
        number = int(entry["ClassType"])
        require(number > 0 and number not in entries, "duplicate class")
        if entry["IsCreateableClass"] == "true":
            direct.add(number)
        entries[number] = dict(code=code, root=entry["ActionListId"], direct=number in direct)
    require(set(entries) == set(range(1, 33)), "roster changed")
    targets, groups, spelling = item_map(items, classes)
    acquired = set()
    for key, source, levels, stage, trainer, end, target in transitions:
        require(target in classes and source in classes and target in targets, "unsupported promotion")
        number = int(classes[target]["ClassType"])
        origin = int(classes[source]["ClassType"])
        require(source == entries[number]["root"] and origin in direct and trainer == end,
                "mismatched root or trainer")
        require(number not in acquired, "duplicate promotion")
        acquired.add(number)
        entries[number].update(quest=key, accepted_level=levels, stage=stage, trainer=trainer,
                               source_class=origin, item_target=targets[target], item_group=groups[target])
    require(len(acquired) == len(targets), "missing registered transition")
    return dict(direct=sorted(direct), quest_targets=sorted(acquired), on_both=sorted(direct & acquired),
                quest_only=sorted(acquired - direct), neither=sorted(set(entries) - direct - acquired),
                roster=entries, item_case_only=spelling)


def negative_checks(classes, transitions, items):
    rejected = []
    for defect in ("extra_target", "altered_trainer", "missing_group", "wrong_root", "duplicate_class"):
        changes = list(transitions)
        catalog = deepcopy(classes)
        objects = list(items)
        if defect == "extra_target":
            changes.append((*changes[0][:-1], "F_SCYTHE_02"))
        if defect == "altered_trainer":
            changes[0] = (*changes[0][:5], "unregistered_trainer", changes[0][6])
        if defect == "missing_group":
            objects = [r for r in items if r[0] != "Group_SC"]
        if defect == "wrong_root":
            catalog["F_SCYTHE_03"]["ActionListId"] = "WARRIOR"
        if defect == "duplicate_class":
            catalog["F_SCYTHE_02"]["ClassType"] = catalog["F_SCYTHE_01"]["ClassType"]
        try:
            join(catalog, changes, objects)
        except ValueError:
            rejected.append(defect)
        else:
            raise ValueError("accepted inconsistent transition: " + defect)
    return rejected


def audit(root):
    static = root / "runs/static-only.db"
    resources = Resources(root / "runtime/Resource/Common/Database")
    with closing(sqlite3.connect(static.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        classes = resources.compare(db, "Class", "ClassInfo", CLASS_FIELDS)
        transitions, scans, copies = promotions(db, resources)
        items = change_items(db, resources)
    result = join(classes, transitions, items)
    result.update(quest_files=scans, quest_copies=copies, item_rows=len(items), xml_sha256=resources.files,
                  source_sha256=file_hash(static), rejected=negative_checks(classes, transitions, items),
                  scope="Static metadata only, not item redemption or promotion results.")
    return result


if __name__ == "__main__":
    result = audit(Path(os.environ["P14_ROOT"]).resolve(strict=True))
    print(json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False))
