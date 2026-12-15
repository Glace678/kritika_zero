# 【模块职责】独立直读全部 Stage XML，以原生父子关系重算逐文件图谱摘要，防止仅统计文件数冒充覆盖。
# 【上游入口与下游输出】zenith_stages_verify.py 传入资源根，输出路径、编码、源哈希、类型、数量与语义摘要。
# 【线程模型与不变量】只读原始 XML，单文件解析、保留顺序；和 Java 解析器不共享代码或中间文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】字段扩展时同步 StageCorpusFingerprint，禁止直接引用 Java 结果。
from decimal import Decimal
import hashlib
from pathlib import Path
import struct
import xml.etree.ElementTree as ET


def field(node, name):
    element = node.find(name)
    return "" if element is None else element.attrib.get("value", "").strip()


def boolean(node, name):
    text = field(node, name).casefold()
    if text not in ("", "true", "false", "0", "1"):
        raise ValueError("Unexpected boolean: " + text)
    return text in ("1", "true")


def bits(text):
    if text == "":
        return ""
    return int.from_bytes(struct.pack(">d", float(text)), "big")


def nanos(text):
    seconds = Decimal(text or "0")
    if seconds == -1:
        return 0
    result = seconds * 1_000_000_000
    if result != int(result) or result < 0:
        raise ValueError("Nonintegral nanoseconds: " + text)
    return int(result)


def vector(text):
    if not text.startswith("(") or not text.endswith(")"):
        raise ValueError("Invalid vector")
    return [bits(s.strip()) for s in text[1:-1].split(",")]


def strings(node, tag):
    entries = node.findall(tag + "/item")
    return {e.get("value", "").strip() for e in entries} - {""}


def population(node):
    for ordinal, actor in enumerate(node.findall("PopInfos/item")):
        repeated = len(actor.findall("Position")) > 1 or len(actor.findall("Direction")) > 1
        yield ("actor", ordinal, field(actor, "NpcId"), field(actor, "DefaultActionId"),
               field(actor, "TeamId") or "NPC", field(actor, "LocationId"),
               field(actor, "Position"), field(actor, "Direction"), repeated)


def trigger(group, info, first, second, direct):
    event = field(info, "Condition/StartEventTypeOfActivateDelay")
    count = 1 if direct else int(field(info, "Repeat/Count"))
    yield ("trigger", first, second, count, nanos(field(info, "Repeat/Interval")),
           boolean(info, "IgnoreMaxMonsterCountInSector"), boolean(group, "IgnoreCountSafetyLock"),
           field(info, "PopGroupSelect/SelectType") == "RANDOM_NOT_DUPLICATION",
           nanos(field(info, "Condition/ActivateDelay")), nanos(field(info, "Condition/MinSectorTime")),
           int(field(info, "Condition/MaxNpcCount")), field(info, "Condition/AdditionalNpcPopQuestId"),
           field(info, "Condition/DestroyedNpcId"), field(info, "EndCondition/DestroyedNpcId"),
           "" if event == "NONE" else event, int(field(info, "Condition/KillCount") or 0),
           boolean(info, "Condition/NotifyKillCountToUi"), boolean(info, "Condition/NotifyActivateDelayToUi"))
    for target in sorted(strings(info, "Condition/KillCountTargetNpcIds")):
        yield ("kill", target)
    for pool in info.findall("PopGroupInfos/item"):
        yield ("pool", bits(field(pool, "RateValue")), len(pool.findall("PopInfos/item")))
        yield from population(pool)


def area_rows(area):
    values = vector(field(area, "SectorCenterPosition"))
    center = values[1] if len(values) == 3 else ""
    yield ("sector", field(area, "Id"), field(area, "SectorPath"), boolean(area, "IsBossSector"), center)
    for gate in area.findall("WarpGates/item"):
        yield ("gate", field(gate, "Id"), *vector(field(gate, "Position")),
               *vector(field(gate, "Direction")), bits(field(gate, "Radius")))
    yield from population(area)
    for first, group in enumerate(area.findall("AdditionalNpcPopInfos/item")):
        direct = group.get("type", "").endswith("::AdditionalNpcPopInfo")
        rows = [group] if direct else group.findall("Infos/item")
        for second, info in enumerate(rows):
            yield from trigger(group, info, first, second, direct)
    for event in area.findall("SectorSpecificEvents/item"):
        zone = event.find("Condition/LocationConditions/item")
        yield ("location", field(event, "Id"), *vector(field(zone, "Position")),
               *vector(field(zone, "Range")), int(field(zone, "UserCount")),
               int(field(event, "Condition/MonsterCount")))
        for index, actor in enumerate(event.findall("Achieve/CreateMonsterInfos/item")):
            yield ("actor", index, field(actor, "NpcId"), field(actor, "DefaultActionId"), "NPC", "",
                   field(actor, "Position"), field(actor, "Direction"), False)


def time_limits(rule):
    limits = {}
    for pair in rule.findall("SectorFailDateTime/item"):
        seconds = int(field(pair, "value/Minute")) * 60 + int(field(pair, "value/Second"))
        limits[field(pair, "key")] = seconds * 1_000_000_000
    return limits


def escorted_npcs(rule):
    result = {}
    for pair in rule.findall("Params/item"):
        if field(pair, "key") == "Npc":
            result[field(pair, "value")] = int(field(rule, "Count"))
    return result


def fail_conditions(stage):
    player = 0
    guarded = {key: 1 for key in strings(stage, "StageFailObjectNpcs")}
    deadlines = {}
    for rule in stage.findall("FailConditions/item"):
        condition = field(rule, "Type")
        if condition == "PLAYER_DIE":
            player = int(field(rule, "Count"))
        elif condition == "NPC_DIE":
            guarded.update(escorted_npcs(rule))
        elif condition == "SECTOR_TIME":
            deadlines.update(time_limits(rule))
        else:
            raise ValueError("Unknown failure rule " + condition)
    return player, guarded, deadlines


def stage_rows(stage):
    maximum = int(field(stage, "RandomSector/MaxRandomSectorSize")) if boolean(stage, "RandomSector/Enable") else 0
    deaths, guardians, deadlines = fail_conditions(stage)
    yield ("stage", field(stage, "Id"), field(stage, "StageType"), field(stage, "StageSelectUIType"),
           int(field(stage, "Level") or 0), field(stage, "StartingSectorId"), maximum,
           int(field(stage, "MaxMonsterCountInSector") or -1), int(field(stage, "TimeAttack/Seconds") or 0),
           bits(field(stage, "TimeAttack/FailEffect/DropCountDecreaseRate") or "0"), deaths)
    for key in sorted({field(pair, "key") for pair in stage.findall("DifficultyInfos/item")}):
        yield ("difficulty", key)
    for key in sorted(strings(stage, "StageObjectNpcs")):
        yield ("stage-object", key)
    for key, count in sorted(guardians.items()):
        yield ("protected", key, count)
    for key, timeout in sorted(deadlines.items()):
        yield ("deadline", key, timeout)
    for link in stage.findall("WarpGateLinkInfos/item"):
        ends = link.findall("Warpgates/item")
        yield ("link", len(ends))
        for end in ends:
            yield ("end", field(end, "StageId"), field(end, "SectorId"), field(end, "WarpGateId"))
    for sector in stage.findall("Sectors/item"):
        yield from area_rows(sector)


def rows_for(root):
    if root.tag == "Stage":
        items = root.findall("item")
        return len(items), (row for item in items for row in stage_rows(item))
    path, key = {
        "StageDifficultySettings": ("item", "Id"),
        "ActionStageActivityInfo": ("ActionStageActivities/item", "StageId"),
        "NpcSummonStageInfo": ("NpcInfos/item", "NpcId"),
        "PracticeStageInfo": ("NpcInfos/item", "NpcId"),
    }[root.tag]
    items = root.findall(path)
    return len(items), (("aux", field(item, key)) for item in items)


def encoding(data):
    if data.startswith(b"\xff\xfe"):
        return "UTF-16LE"
    if data.startswith(b"\xfe\xff"):
        return "UTF-16BE"
    return "UTF-8"


def digest_rows(rows):
    digest = hashlib.sha256()
    for row in rows:
        line = "\t".join(str(x).lower() if isinstance(x, bool) else str(x) for x in row)
        digest.update((line + "\n").encode("utf-8"))
    return digest.hexdigest()


def inspect(resources: Path):
    root = resources / "Common/Database/Stage"
    paths = sorted(root.rglob("*"))
    if any(path.is_symlink() for path in paths):
        raise ValueError("Symbolic links are not part of the stage corpus")
    manifest = {}
    for path in paths:
        if not path.is_file() or path.suffix.lower() != ".xml":
            continue
        data = path.read_bytes()
        container, = ET.fromstring(data)
        count, content = rows_for(container)
        name = path.relative_to(root).as_posix()
        manifest[name] = [encoding(data), hashlib.sha256(data).hexdigest(), container.tag,
                          str(count), digest_rows(content)]
    return manifest, sum(p.is_dir() for p in paths)
