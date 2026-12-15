# 【模块职责】逐条核验技能触发所需原始状态、说明、动作和服务端回执；不可用说明文本替代脚本判定。
# 【上游入口与下游输出】输入本地计时回执、类和技能 XML、白名单静态表；输出逐职业命中链和未决条件。
# 【线程模型与不变量】单线程只读，状态初值不等于施法时真值，不模拟或发放资源。
# 【安全修改指南（供人类与轻量 AI 阅读）】不得据估算补符咒、加流动或宣称脚本已执行；不操作真人存档。

import argparse
from collections import Counter
from contextlib import closing
from copy import deepcopy
import json
import os
from pathlib import Path
import re
import sqlite3

from zenith_combat_catalog import Resources, file_hash, require
from zenith_combat_verify import load


CLASSES = {
    10: ("IsAlterReady",),
    31: ("MaxCharmGauge", "CurrentCharmGauge"),
    32: ("FlowOfLiquidCount", "FlowOfLiquidDecCount", "FlowTwoSkillCheck"),
}
EXPECTED = {
    "TearOff": (10, "IsAlterReady"),
    "FireCharm": (31, "IsCharmUse"),
    "SuppressorCharm": (31, "IsCharmUse"),
    "WaveSlash": (32, "IsFlowSkillCanUse"),
}
RELATED = ("FlowOfLiquid", "FlowOne", "FlowTwo", "ThirdSlash", "DoubleThrust",
           "ButterFlyDream", "RampageCharm", "FlashSword_Slash", "ImpactSmash")
BUFFS = ("FlowOfLiquid_Buff", "FlowOne_Buff", "AddCharmBuff", "RampageCharm_ChargeCharm",
         "SuppressorCharm_Stop")


def entry(resources, path, group, key):
    items = resources.xml(path).findall(group + "/item")
    matches = [node for node in items if node.find("Id").get("value") == key]
    require(len(matches) == 1, "missing or duplicate record: " + key)
    return matches[0]


def defaults(db, catalog, resources):
    result = {}
    for number, keys in CLASSES.items():
        cls = catalog["classes"][str(number)]
        origin = cls["file"]
        data = entry(resources, origin, "Class", cls["code"])
        pairs = data.findall("DefaultStatus/item")
        status = {}
        for key in keys:
            values = [x.find("value").get("value") for x in pairs if x.find("key").get("value") == key]
            rows = db.execute("""SELECT status_type,value,source FROM class_actor_status_default
                               WHERE class_id=? AND status_key=?""", (cls["code"], key)).fetchall()
            require(len(rows) == 1 and values == [rows[0][1]] and rows[0][2] == origin + "/DefaultStatus",
                    "unmatched class status")
            status[key] = dict(kind=rows[0][0], value=values[0])
        opening = data.find("StageDefaultActionId").get("value")
        result[number] = dict(code=cls["code"], initial=status, stage_action=opening)
    return result


def fields(node, specs):
    items = []
    for key in specs:
        values = node.findall(key)
        require(len(values) <= 1, "duplicate field " + key)
        items.append(values[0].get("value") if values else None)
    return tuple(items)


def tooltip(db, resources, skill):
    records = db.execute("""SELECT src_file,Desc,DescAttribute,Desc_cn,DescAttribute_cn
                           FROM SkillTooltipInfo WHERE Id=?""", (skill,)).fetchall()
    require(len(records) == 1, "ambiguous localized tooltip")
    path, first, next_key, brief, detail = records[0]
    source = entry(resources, path, "SkillTooltips", skill)
    require(fields(source, ("Desc", "DescAttribute")) == (first, next_key), "tooltip key drift")
    return dict(file=path, desc_key=first, attribute_key=next_key, desc=brief, detail=detail)


def buffs(db, resources):
    collection = {}
    for name in BUFFS:
        rows = db.execute("""SELECT src_file,StateId,MaxDuplicationCount FROM Buff WHERE Id=?""",
                          (name,)).fetchall()
        require(len(rows) == 1, "ambiguous game buff")
        path, state, limit = rows[0]
        entity = entry(resources, path, "Buffs", name)
        require(fields(entity, ("StateId", "MaxDuplicationCount")) == (state, limit), "buff differs")
        collection[name] = dict(file=path, state=state, maximum=limit)
    return collection


def declarations(db, resources, classes):
    result = {}
    for skill, (number, script) in EXPECTED.items():
        rows = db.execute("""SELECT src_file,OwnerClassType,SkillActivateCondition_Enable,
                             SkillActivateCondition_ScriptFuncName,SkillActivateCondition_DeactivatedMessage,
                             ActionListInfo_StartActionId,SkillDetailInfo_ConsumeMp,
                             SkillActivateCondition_DeactivatedMessage_cn FROM Skill WHERE Id=?""",
                          (skill,)).fetchall()
        require(len(rows) == 1, "multiple trigger declarations")
        path, owner, enabled, rule, message, action, debit, cn = rows[0]
        data = entry(resources, path, "Skills", skill)
        values = fields(data, ("OwnerClassType", "SkillActivateCondition/Enable",
                               "SkillActivateCondition/ScriptFuncName",
                               "SkillActivateCondition/DeactivatedMessage",
                               "ActionListInfo/StartActionId", "SkillDetailInfo/ConsumeMp"))
        require(values == (owner, "true", script, message, action, debit), "skill metadata differs")
        require(owner == classes[number]["code"] and enabled == "true" and rule == script, "wrong scope")
        result[skill] = dict(class_number=number, script=script, deactivated=cn, action=action, mana_raw=debit)
    return result


def transitions(db, classes):
    names = {}
    for info in classes.values():
        names.update(info["initial"])
    names["FlowOfLiquid_Buff"] = None
    query = """SELECT a.Id,s.Id,s.StartTime,s.EndTime,s.Params_key,s.Params_value,a.src_file
               FROM State s JOIN ActionInfo a ON s._parent_table='ActionInfo' AND a.row_id=s._parent_row_id
               AND a.src_file=s.src_file WHERE s.Params_value IN ({})
               ORDER BY s.row_id""".format(",".join("?" for _ in names))
    players = []
    others = Counter()
    for action, opcode, start, end, param, value, file in db.execute(query, tuple(names)):
        if file.startswith("Action/Player/"):
            players.append(dict(action=action, transition=opcode, start=start, end=end, field=param,
                                value=value, origin=file))
        else:
            others[value] += 1
    return dict(player=players, excluded_nonplayer=others)


def source(root, catalog):
    resources = Resources(root / "runtime/Resource/Common/Database")
    db_path = root / "runs/static-only.db"
    require(catalog["seed_sha256"] == file_hash(db_path), "not the original static source")
    with closing(sqlite3.connect(db_path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        classes = defaults(db, catalog, resources)
        skills = declarations(db, resources, classes)
        texts = {key: tooltip(db, resources, key) for key in (*EXPECTED, *RELATED)}
        effects = buffs(db, resources)
        actions = transitions(db, classes)
    return dict(classes=classes, skills=skills, tips=texts, effects=effects, actions=actions,
                files=resources.files, seed=catalog["seed_sha256"])


def constraints(data):
    state = data["classes"]
    require(state[10]["initial"]["IsAlterReady"] == {"kind": "Bool", "value": "true"}, "alter default")
    marks = state[31]["initial"]
    cap = int(marks["MaxCharmGauge"]["value"])
    require(cap > 0 and cap == int(marks["CurrentCharmGauge"]["value"]), "charm default")
    intervals = set()
    for name in ("FireCharm", "SuppressorCharm"):
        require(data["skills"][name]["deactivated"] == "暂无持有符咒", "no absence condition")
        desc = data["tips"][name]["desc"]
        cost = re.findall(r"使用(\d+)个符咒", desc)
        delay = re.findall(r"符咒将在(\d+)秒后再次生成", desc)
        require(cost == ["1"] and len(delay) == 1, "no single-unit regeneration text")
        intervals.add(int(delay[0]))
    require(len(intervals) == 1 and min(intervals) > 0, "inconsistent charge time")
    effect = data["effects"]["FlowOfLiquid_Buff"]
    limit = int(effect["maximum"])
    source_text = data["tips"]["FlowOfLiquid"]["detail"]
    require("buff最多可叠加：" + str(limit) in source_text, "flow cap drift")
    require("艺道" in data["tips"]["WaveSlash"]["detail"] and "电艺" in data["tips"]["WaveSlash"]["detail"],
            "unbound passive selection")
    require("消耗3层" in data["tips"]["FlowTwo"]["detail"], "FlowTwo cost drift")
    return dict(charm_initial=cap, charm_recovery_seconds=min(intervals), flow_cap=limit)


def burst(casts, policy):
    width = policy["charm_recovery_seconds"] * 1_000_000_000
    peak = []
    for index, current in enumerate(casts):
        end = current["ack_ns"]
        recent = [x for x in casts[:index + 1] if current["sector"] == x["sector"]
                  and 0 < end - x.get("write_ns", x["sent_ns"]) < width]
        if len(recent) > len(peak):
            peak = recent
    return dict(casts=len(peak), sector=peak[0]["sector"],
                span_ns=peak[-1]["ack_ns"] - peak[0].get("write_ns", peak[0]["sent_ns"]),
                inputs=[x["skill"] for x in peak], exceeds_initial=len(peak) > policy["charm_initial"],
                basis="pre-send to ACK" if "write_ns" in peak[0] else "post-send to ACK")


def condition_rows(run, roles, bounds, contact):
    events = []
    by_role = {}
    for role in roles:
        number = role["number"]
        require(number not in by_role, "duplicate role")
        by_role[number] = role
        for index, cast in enumerate(role["casts"]):
            if cast["skill"] not in EXPECTED:
                continue
            key = cast["skill"]
            owner, script = EXPECTED[key]
            require(number == owner and cast["cost_matches"], "conditional cast changed")
            has_hit = "contact" in cast
            event = dict(number=number, ordinal=index + 1, skill=key, script=script,
                         after_ms=(cast["sent_ns"] - role["begin_ns"]) / 1e6, debit=cast["projected_cost"],
                         wire_hp=has_hit, previous=None if not index else role["casts"][index - 1]["skill"])
            if contact is not None:
                sample = contact[number]["samples"][index]
                require(sample["skill"] == key and sample["script_not_verified"] == script,
                        "unbound skill observer")
                require(has_hit == ("applied" in sample), "mismatched linked damage")
                if has_hit:
                    event["object_bound_loss"] = sample["applied"]["loss"]
            events.append(event)
    require(len(events) == run["unverified_script_inputs"], "unaccounted conditional cast")
    require({x["skill"] for x in events} == set(run["unverified_script_skills"]), "wrong trigger set")
    charms = [x for x in by_role[31]["casts"] if x["skill"] in ("FireCharm", "SuppressorCharm")]
    return dict(events=events, by_function=Counter(x["script"] for x in events),
                matched_hp=sum(x["wire_hp"] for x in events), has_contact_journal=contact is not None,
                charm_peak=burst(charms, bounds))


def observed(work, bounds, seed):
    result = load(work / "verified.json")
    run = load(work / "combat.json")
    require(run["seed"]["source_hash"] == seed and run["jar"] == result["jar"], "wrong observed run")
    require(result["evidence_sha256"] == file_hash(work / "combat.json"), "changed run")
    details = None
    if run.get("contact_trace"):
        bound = load(work / "contact-verified.json")
        require(bound["minute_sha256"] == file_hash(work / "verified.json") and bound["jar"] == run["jar"],
                "wrong contact review")
        require(bound["observed_sha256"] == file_hash(work / "practice-contacts.tsv"), "changed journal")
        details = {x["number"]: x for x in bound["roles"]}
    data = condition_rows(result, run["roles"], bounds, details)
    data.update(review_sha256=file_hash(work / "verified.json"), jar=run["jar"])
    return data


def checks(data):
    cases = [
        ("wrong_initial", ("classes", 31, "initial", "CurrentCharmGauge", "value"), "0"),
        ("missing_trigger", ("skills", "FireCharm", "deactivated"), ""),
        ("missing_cost", ("tips", "SuppressorCharm", "desc"), ""),
        ("flow_limit", ("effects", "FlowOfLiquid_Buff", "maximum"), "2"),
        ("flow_consumption", ("tips", "FlowTwo", "detail"), ""),
        ("npc_as_actor", ("classes", 10, "initial", "IsAlterReady", "value"), "false"),
    ]
    rejected = []
    for label, keys, value in cases:
        corrupted = deepcopy(data)
        slot = corrupted
        for key in keys[:-1]:
            slot = slot[key]
        slot[keys[-1]] = value
        try:
            constraints(corrupted)
        except ValueError:
            rejected.append(label)
        else:
            raise ValueError("corrupted evidence accepted: " + label)
    return rejected


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("tags", nargs="+")
    args = parser.parse_args()
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    base = root / "runs/social"
    require(len(set(args.tags)) == len(args.tags), "duplicate run")
    for tag in args.tags:
        require(re.fullmatch(r"combat-minute\d{2}", tag), "unexpected observation")
        require((base / tag).resolve(strict=True) == base / tag, "untrusted output")
    static = source(root, load(base / args.tags[0] / "catalog.json"))
    rules = constraints(static)
    runs = {tag: observed(base / tag, rules, static["seed"]) for tag in args.tags}
    notes = [
        "Uses only checked synthetic trial evidence and static assets, not live user data.",
        "Initial class state is not the state when a skill was cast. No original script predicates executed here.",
        "Charm peak tests a tooltip-only model, without additional restoration. It is not a rejection rule.",
        "Mapped player states do not prove action execution, effect sign, lifetime, collision or trigger order.",
        "Only same-object journals bind damage to a cast. Other runs report adjacent HP frames, not skill damage.",
    ]
    print(json.dumps(dict(sources=static, constraints=rules, runs=runs, notes=notes, rejected=checks(static)),
                     indent=2, ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    main()
