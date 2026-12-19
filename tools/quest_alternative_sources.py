"""【模块职责】从原版 CN XML 精确提取成长任务和各副本的真实敌人名。
【上游入口与下游输出】从原版任务表和四张副本取原始节点，生成隔离回归夹具。
【线程模型与不变量】一次只读一份原文件；提取的任务目标键和数量逐字保持。
【安全修改指南】只读原始规则和地图，不打开任何玩家库，不合成物品奖励。
"""
import hashlib
import json
from pathlib import Path
import sys
from xml.etree import ElementTree


QUEST_IDS = ("Rg09Village01_GrowUp_042", "Rg09Village01_GrowUp_043", "Ep01Stage03_006")
RULE = "Quest/Quest_CN.xml"


def xml_value(node, path):
    return node.find(path).get("value")


def originals(database):
    enable = ElementTree.parse(database / "QuestList.xml").getroot()[0]
    assert any(item.get("value").endswith("/" + RULE) for item in enable)
    quest = database / RULE
    chosen = {}
    for node in ElementTree.parse(quest).getroot().iter("item"):
        if node.get("type") == "Apple::StaticDatabase::Quest" and xml_value(node, "Id") in QUEST_IDS:
            key = xml_value(node, "Id")
            assert key not in chosen
            chosen[key] = node
    assert set(chosen) == set(QUEST_IDS)
    return chosen


def select(depot, out):
    chosen = originals(depot)
    sources = {RULE: hashlib.sha256((depot / RULE).read_bytes()).hexdigest()}
    for index, key in enumerate(QUEST_IDS):
        node = chosen[key]
        assert len(node.findall("CompleteCondition/NpcConditions/item")) == 1
        raw = ElementTree.tostring(node, encoding="utf-8").strip()
        (out / f"mission-{index}.xml").write_bytes(raw)
    for key in QUEST_IDS[:2]:
        objective = chosen[key].find("CompleteCondition/NpcConditions/item")
        alternatives = xml_value(objective, "Key").split("|")
        assert xml_value(objective, "Type") == "ID" and xml_value(objective, "Value") == "1"
        stages = [child.get("value") for child in objective.find("ApprovedStages")]
        assert len(stages) == len(alternatives) == 4
        for stage, target in zip(stages, alternatives, strict=True):
            relative = f"Stage/Action/{stage}.xml"
            original = depot / relative
            seen = {r.get("value") for r in ElementTree.parse(original).getroot().iter("NpcId")}
            assert seen.intersection(alternatives) == {target}
            sources[relative] = hashlib.sha256(original.read_bytes()).hexdigest()
    settings = depot / "QuestSetting.xml"
    limit = xml_value(ElementTree.parse(settings).getroot(), ".//MaximumNumberOfAcceptedQuests")
    assert 1 <= int(limit) <= 1000
    (out / "quest-limit.txt").write_text(limit + "\n", encoding="ascii")
    sources["QuestSetting.xml"] = hashlib.sha256(settings.read_bytes()).hexdigest()
    (out / "authored-sources.json").write_text(json.dumps(sources, indent=2) + "\n")


if __name__ == "__main__":
    select(Path(sys.argv[1]), Path(sys.argv[2]))
