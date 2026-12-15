# 【模块职责】逐职业核对 ClassInfo、Skill、静态动作与可学习关系。只读，不生成伤害或战斗回执。
# 【上游入口与下游输出】使用静态空库和 Resource/Common/Database；输出按职业可核对的 JSON。
# 【线程模型与不变量】单线程；源表只读不可变，路径、字段、归属和重复定义必须精确核对。
# 【安全修改指南（供人类与轻量 AI 阅读）】不读账号或存档。缺少起手动作或链接时不得推测可取消帧。

from collections import Counter, defaultdict
from contextlib import closing
import hashlib
import json
import math
import os
from pathlib import Path
import sqlite3
from xml.etree import ElementTree


CLASS_FIELDS = ("Id", "ClassType", "ActionListId", "IsCreateableClass", "DefaultSkills")
DETAILS = ("MaxLevel", "AttackNum", "AttackPowerRate", "AttackPowerRatePerLevel",
           "ConsumeMp", "Cooldown", "MinLevelToLearn", "SpToLearn")
SKILL_FIELDS = ("Id", "SkillType", "OwnerClassType", "UsableClassTypeList",
                "ActionListInfo/StartActionId", "ActionListInfo/ActionIdList",
                "ElementalAttribute", "PhysicalAttribute") + tuple("SkillDetailInfo/" + k for k in DETAILS)


def require(condition, label):
    if not condition:
        raise ValueError(label)


def file_hash(file):
    with file.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def value(node, path, conflicts):
    entries = node.findall(path)
    if not entries:
        return ""
    if all(item.get("type") == "array" for item in entries):
        return "|".join(child.get("value", "") for item in entries for child in item.findall("item"))
    values = [entry.get("value", "") for entry in entries]
    if len(set(values)) != 1:
        conflicts[path] = values
    return entries[0].get("value", "")


class Resources:
    def __init__(self, directory):
        self.root = directory.resolve(strict=True)
        self.files = {}
        self.case_changes = {}
        self.conflicts = {}

    def xml(self, relative):
        path = self.root / relative
        require(not Path(relative).is_absolute() and ".." not in Path(relative).parts, "resource path")
        if not path.is_file():
            matches = [item for item in path.parent.iterdir() if item.name.casefold() == path.name.casefold()]
            require(len(matches) == 1, "unresolved resource " + relative)
            path = matches[0]
            self.case_changes[relative] = path.relative_to(self.root).as_posix()
        require(path.resolve(strict=True).is_relative_to(self.root) and not path.is_symlink(), "unsafe resource")
        data = path.read_bytes()
        self.files[path.relative_to(self.root).as_posix()] = hashlib.sha256(data).hexdigest()
        utf16 = data.startswith((b"\xff\xfe", b"\xfe\xff"))
        return ElementTree.fromstring(data.decode("utf-16" if utf16 else "utf-8-sig"))

    def listed(self, name):
        key = name + "List"
        manifest = self.xml(key + ".xml")
        for item in manifest.findall(key + "/item"):
            text = item.get("value", "")
            require(item.get("type") == "resource" and text.startswith("/Database/"), "manifest entry")
            path, _, owner = text.removeprefix("/Database/").partition("|")
            yield path, owner

    def compare(self, db, name, table, fields):
        columns = ", ".join("[" + k.replace("/", "_") + "]" for k in fields)
        query = "SELECT src_file, " + columns + " FROM " + table
        original = Counter()
        for row in db.execute(query):
            if row[0].casefold().startswith(name.casefold() + "/"):
                original[(row[0].casefold(), *[v or "" for v in row[1:]])] += 1
        result = {}
        child = "Class" if name == "Class" else "Skills"
        for path, _ in self.listed(name):
            require(path.startswith(name + "/") and path.endswith(".xml"), "wrong manifest group")
            for node in self.xml(path).findall(child + "/item"):
                conflicts = {}
                record = tuple(value(node, key, conflicts) for key in fields)
                if conflicts:
                    require(name == "Skill" and "Id" not in conflicts, "ambiguous identity")
                    self.conflicts[record[0]] = conflicts
                key = (path.casefold(), *record)
                require(original[key] == 1 and record[0] not in result, "XML/SDB mismatch: " + record[0])
                original[key] -= 1
                result[record[0]] = dict(zip(fields, record, strict=True), file=path)
        require(result and original.total() == 0, "unmatched SDB rows: " + table)
        return result


def definition(record):
    if record["SkillType"] != "ACTIVE":
        return None
    ref = "SkillDetailInfo/"
    try:
        maximum, hits = (int(record[ref + key]) for key in DETAILS[:2])
        rate, growth, mana, cooldown = (float(record[ref + key]) for key in DETAILS[2:6])
    except ValueError:
        return None
    if (maximum < 1 or not 1 <= hits <= 256 or not math.isfinite(rate + growth + mana + cooldown)
            or rate <= 0 or min(growth, mana, cooldown) < 0):
        return None
    return dict(skill=record["Id"], file=record["file"], owner=record["OwnerClassType"],
                usable=record["UsableClassTypeList"].split("|"), maximum=maximum,
                hits=hits, rate=rate, growth=growth, mana=mana, cooldown=cooldown,
                start=record["ActionListInfo/StartActionId"],
                actions=record["ActionListInfo/ActionIdList"].split("|"),
                learn_level=record[ref + "MinLevelToLearn"], sp=record[ref + "SpToLearn"])


def sdbm(text):
    result = 0
    for char in text:
        result = (result * 65599 + ord(char)) & 0xFFFFFFFF
    return result


def player_actions(db, resources):
    owners = {}
    for path, raw_owner in resources.listed("Action"):
        if not path.startswith("Action/Player/"):
            continue
        owner = raw_owner.strip()
        require(owner and owner not in owners, "ambiguous player actions")
        owners[owner] = path
    actions = defaultdict(list)
    query = """SELECT src_file, Id, row_id, PlayTime, NextActionId, ExpectedHitCount
               FROM ActionInfo WHERE src_file LIKE 'Action/Player/%' ORDER BY row_id"""
    for file, action, row, seconds, following, expected in db.execute(query):
        actions[file, action].append(dict(file=file, row=row, seconds=seconds,
                                           following=following, expected_hits=expected))
    links = defaultdict(list)
    query = """SELECT c.src_file, c.Id, l.row_id, l.StartTime, l.EndTime, l.ChangeTime, l.NextActionId
               FROM LinkedAction AS l JOIN ActionCommand AS c ON l._parent_table='ActionCommand'
               AND CAST(l._parent_row_id AS INTEGER)=c.row_id AND c.src_file=l.src_file
               WHERE c.src_file LIKE 'Action/Player/%' ORDER BY l.row_id"""
    for file, action, row, start, end, change, following in db.execute(query):
        links[file, action].append(dict(row=row, start=start, end=end, change=change, following=following))
    return owners, actions, links


def observed_start(skill, sources, actions, links):
    # A unique declaration is not proof of complete action lifetime, cancel condition or bone contact.
    rows = []
    for file in sources:
        rows.extend(actions.get((file, skill["start"]), ()))
    if len(rows) != 1:
        return dict(candidates=len(rows))
    source = rows[0]
    return dict(candidates=1, action=source, links=links.get((source["file"], skill["start"]), []))


def projectiles(db):
    groups = defaultdict(list)
    query = """SELECT SkillIds, AttackPowerRate FROM Projectile
               WHERE SkillIds IS NOT NULL AND AttackPowerRate IS NOT NULL
               ORDER BY src_file, CAST(_ordinal AS INTEGER), row_id"""
    for key, rate in db.execute(query):
        groups[key].append(rate)
    return groups


def class_edges(db, classes, skills, definitions, owners, actions, links):
    codes = {}
    query = """SELECT CAST(class_type AS INTEGER), class_code, skill_id, source
               FROM class_skill ORDER BY class_type, skill_id, source"""
    edges = defaultdict(lambda: defaultdict(list))
    missing, excluded = [], []
    for number, code, name, relation in db.execute(query):
        require(code in classes and int(classes[code]["ClassType"]) == number, "bad class_skill edge")
        require(relation in ("default", "learnable"), "unknown skill source")
        edges[code][name].append(relation)
        if name not in skills:
            missing.append([number, name, relation])
    counts = Counter()
    for code, info in sorted(classes.items(), key=lambda entry: int(entry[1]["ClassType"])):
        number = int(info["ClassType"])
        available = edges[code]
        defaults = [name for name, sources in available.items() if "default" in sources]
        require(sorted(defaults) == sorted(info["DefaultSkills"].split("|")), "default skills " + code)
        require(code in owners and info["ActionListId"] in owners, "owner missing " + code)
        sources = sorted({owners[code], owners[info["ActionListId"]]})
        candidates = {}
        for name, relations in available.items():
            if name not in definitions:
                continue
            skill = definitions[name]
            if skill["owner"] != code and code not in skill["usable"]:
                excluded.append([number, name])
                continue
            action = observed_start(skill, sources, actions, links)
            action["sources"] = relations
            candidates[name] = action
            counts["cast_edges"] += 1
            counts["rate_sequences"] += skill["exact_segments"]
            counts["unique_starts"] += action["candidates"] == 1
            if "action" in action and action["action"]["seconds"]:
                counts["positive_start_time"] += float(action["action"]["seconds"]) > 0
            counts["with_command_rows"] += bool(action.get("links"))
        require(number not in codes and candidates, "empty/duplicate class " + code)
        codes[number] = dict(code=code, file=info["file"], root=info["ActionListId"],
                             action_sources=sources, direct=info["IsCreateableClass"] == "true",
                             defaults=defaults, candidates=candidates)
    require(set(codes) == set(range(1, 33)), "32-class roster changed")
    return codes, missing, excluded, counts


def class_catalog(db, resources):
    classes = resources.compare(db, "Class", "ClassInfo", CLASS_FIELDS)
    skills = resources.compare(db, "Skill", "Skill", SKILL_FIELDS)
    definitions = {key: details for key, node in skills.items() if key not in resources.conflicts
                   and (details := definition(node))}
    require(len({sdbm(name) for name in definitions}) == len(definitions), "ambiguous cast hash")
    owners, actions, links = player_actions(db, resources)
    shots = projectiles(db)
    for skill in definitions.values():
        rates = shots.get(skill["skill"], [])
        skill["projectile_rates"] = rates
        skill["exact_segments"] = (len(rates) == skill["hits"]
                                   and all(math.isfinite(float(x)) and float(x) > 0 for x in rates))
    codes, missing, excluded, counts = class_edges(db, classes, skills, definitions, owners, actions, links)
    edge_count = db.execute("SELECT count(*) FROM class_skill").fetchone()[0]
    counts.update(classes=len(codes), direct=sum(item["direct"] for item in codes.values()),
                  skills=len(skills), active=sum(x["SkillType"] == "ACTIVE" for x in skills.values()),
                  cast_definitions=len(definitions), class_skill_rows=edge_count)
    return dict(scope="static_sources_only", counts=dict(counts), missing_edges=missing,
                disallowed_edges=excluded, classes=codes, skills=definitions, files=resources.files,
                case_changes=resources.case_changes, quarantined=resources.conflicts,
                damage_claim=False, complete_rotation_claim=False)


def static_catalog(root):
    seed = root / "runs/static-only.db"
    source = json.loads((root / "reports/static-seed.json").read_text(encoding="utf-8"))
    require(not seed.is_symlink() and seed.is_file() and seed.stat().st_size == source["output_bytes"],
            "static-only seed required")
    require(source["stock_unchanged"] and source["output_sha"] == file_hash(seed), "seed digest")
    require(source["empty"]["account"] == 0 and source["empty"]["game_character"] == 0, "nonempty seed")
    resources = Resources(root / "runtime/Resource/Common/Database")
    with closing(sqlite3.connect(seed.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        result = class_catalog(db, resources)
    result["seed_sha256"] = source["output_sha"]
    return result


if __name__ == "__main__":
    print(json.dumps(static_catalog(Path(os.environ["P14_ROOT"]).resolve(strict=True)),
                     ensure_ascii=False, indent=2, allow_nan=False))
