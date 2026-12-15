# 【模块职责】对既能直接建角又有正式转职任务的重叠职业，另跑注册的试炼入口。
# 【上游入口与下游输出】仅供 zenith_combat_loopback 和 minute_verify，受限合成库、静态源和原始任务。
# 【线程模型与不变量】进场前单线程确定三条唯一任务，逐次验原始创建身份、任务、导师与选项。
# 【安全修改指南（供人类与轻量 AI 阅读）】初始 Lv15 和 40 点仅是断线合成起点，不是正常角色养成或代发转职。

from contextlib import closing
from functools import lru_cache
from hashlib import sha256
import os
from pathlib import Path
import sqlite3
from xml.etree import ElementTree

from zenith_combat_catalog import require
from zenith_combat_paths import audit


@lru_cache(maxsize=1)
def registered():
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    report = audit(root)
    require(report["on_both"] == [19, 20, 21], "registered dual roster changed")
    seed = root / "runs/static-only.db"
    result = {}
    with closing(sqlite3.connect(seed.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        for number in report["on_both"]:
            info = report["roster"][number]
            records = db.execute("SELECT definition_xml FROM quest_rule_definition WHERE quest_id=?",
                                 (info["quest"],)).fetchall()
            require(len(records) == 1, "ambiguous promotion source")
            xml = ElementTree.fromstring(records[0][0])
            require(not xml.findall("CompleteReward/SelectableItems/item/key"), "unexpected selectable reward")
            require(info["direct"] and info["source_class"] == 18 and info["accepted_level"] == "(15 , 150)",
                    "unapproved initialization")
            result[number] = info
    return result


def trials(server, keys, original):
    from track4_promotion_and_perf_e2e import branches
    rules = registered()
    require(list(rules) == keys, "run the complete overlap only")
    choices = {entry[5]: entry for entry in branches(server)}
    out = {}
    for number, info in rules.items():
        case = choices[number]
        quest, base, source, gender, target, end, stage, trainer, reward = case
        require(original[number][:2] == ("create", number), "not directly creatable")
        require((quest, base, source) == (info["quest"], info["root"], info["source_class"]), "source changed")
        require((target, end) == (info["code"], number), "target changed")
        require((stage, trainer, reward) == (info["stage"], info["trainer"], ""), "trial condition changed")
        require(original[source][:3] == ("create", source, gender), "invalid starting identity")
        out[number] = ("trial", source, gender, case)
    return out


def confirm(role):
    from gameplay_e2e import wstr
    info = registered()[role["number"]]
    trial = role.get("trial") or {}
    require(role["path"] == "trial" and role["base"] == info["source_class"], "unproven alternate path")
    require(role["code"] == info["code"] and role["role_level"] == 15, "wrong trial level or identity")
    for key in ("quest", "stage", "trainer"):
        require(trial.get(key) == info[key], "unexpected trial " + key)
    body = wstr(info["quest"]) + wstr("") + bytes(1)
    completion = trial["requests"][-1]
    require(completion["opcode"] == "0x138" and completion["payload_sha256"] == sha256(body).hexdigest(),
            "unmatched registered outcome")
