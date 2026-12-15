# 【模块职责】将同包直接建角和转职重叠实测对应到原始职业、任务、导师和已学技能，隔离模拟身份。
# 【上游入口与下游输出】输入同一构建的全职业批次与重叠职业批次，输出按入口的互斥计数与证据。
# 【线程模型与不变量】只读，逐次复核。不同库的同号角色视为不同样本；同一职业双路径只算一个职业。
# 【安全修改指南（供人类与轻量 AI 阅读）】不得把合成起始等级、快捷栏授予或重复路径冒充原生养成。

import argparse
from collections import Counter
from contextlib import closing
from copy import deepcopy
import json
import os
from pathlib import Path
import re
import sqlite3
import sys
from xml.etree import ElementTree

from zenith_combat_catalog import file_hash, require, static_catalog
from zenith_combat_minute_verify import target_flags, validate, verify_entities
from zenith_combat_paths import audit
from zenith_combat_verify import check_evidence, digest, load, source_rows


def mentor_origin(db, info, trial):
    stage, trainer, key = info["stage"], info["trainer"], info["quest"]
    scripted = db.execute("""SELECT p.npc_id,p.source FROM promotion_trial_mentor p
                           JOIN promotion_local_npc n ON n.source=p.source AND n.stage_id=p.stage_id
                           AND n.npc_id=p.trainer_id WHERE n.quest_id=? AND p.stage_id=? AND p.trainer_id=?""",
                          (key, stage, trainer)).fetchall()
    placed = db.execute("""SELECT f.Id FROM FixedNpc f JOIN Sector s ON f._parent_table='Sector'
                         AND s.row_id=f._parent_row_id JOIN StageInfo t ON s._parent_table='StageInfo'
                         AND t.row_id=s._parent_row_id WHERE t.Id=? AND s.Id='Sector01' AND f.Id=?""",
                        (stage, trainer)).fetchall()
    require(len(scripted) + len(placed) == 1, "missing or ambiguous mentor origin")
    require(trial["mentor"] == ("scripted" if scripted else "spawned"), "wrong mentor category")
    requests = [x["opcode"] for x in trial["requests"]]
    require(requests.count("0x3bb9") == len(scripted), "inconsistent mentor request count")
    if not scripted:
        return dict(route="spawned", source=placed[0][0])
    npc, source = scripted[0]
    action = Path(source.replace("\\", "/")).stem
    query = """SELECT n.Id FROM PopInfo p JOIN Sector s ON p._parent_table='Sector'
               AND s.row_id=p._parent_row_id JOIN StageInfo f ON s._parent_table='StageInfo'
               AND f.row_id=s._parent_row_id JOIN Npc n ON n.Id=p.NpcId
               WHERE f.Id=? AND s.Id='Sector01' AND p.NpcId=? AND n.ActionListId=?"""
    require(db.execute(query, (stage, npc, action)).fetchall() == [(npc,)], "unmatched trainer origin")
    return dict(route="scripted", source=npc, action=action)


def receipts(trial, role, selection):
    from gameplay_e2e import wstr
    expected_body = wstr(trial["quest"]) + wstr(selection) + bytes(1)
    begin, finish = trial["requests"][-2:]
    require(digest(expected_body) == finish["payload_sha256"], "unbound 0x0138 request")
    require([begin["opcode"], finish["opcode"]] == ["0x4b2", "0x138"], "wrong operation")
    active = [x for x in trial["receipts"] if x["opcode"] == "0xe9fa" and x["bound"]
              and begin["sent_ns"] < x["ns"] < finish["sent_ns"]]
    complete = [x for x in trial["receipts"] if x["opcode"] == "0x150d" and x["bound"]
                and finish["sent_ns"] < x["ns"] < role["selection_ns"]]
    require(len(active) == len(complete) == 1, "missing bound quest operation")
    return dict(accepted_sha=active[0]["digest"], submission_sha=finish["payload_sha256"],
                completion_sha=complete[0]["digest"], notice_sha=digest(bytes.fromhex(trial["confirmation"])))


def trial_proof(db, info, role, cls):
    trial = role["trial"]
    for key in ("quest", "stage", "trainer"):
        require(trial[key] == info[key], "unexpected quest rule field: " + key)
    require(role["base"] == info["source_class"] and role["role_level"] == 15, "unregistered parent or level")
    require(info["accepted_level"] == "(15 , 150)", "trial level changed")
    require(trial["transition"] == [[info["root"], info["code"]]], "different persisted transition")
    require(trial["grants"] == len(set(cls["defaults"])) >= len(role["learned"]), "wrong grant count")
    source = "promotion:" + info["quest"]
    for name, level, origin in role["learned"]:
        require(name in cls["defaults"] and level == 1 and origin == source, "non-default trial candidate")
    require(all(x["source"] == source for x in role["casts"]), "non-trial skill supplied")
    xml = db.execute("SELECT definition_xml FROM quest_rule_definition WHERE quest_id=?",
                     (info["quest"],)).fetchall()
    require(len(xml) == 1 and not ElementTree.fromstring(xml[0][0]).findall(
        "CompleteReward/SelectableItems/item/key"), "unspecified selectable choice")
    return dict(quest=info["quest"], source_class=info["source_class"], stage=info["stage"],
                trainer=info["trainer"], origin=mentor_origin(db, info, trial),
                bound=receipts(trial, role, ""), grants_count=trial["grants"])


def direct_skills(db, role, cls):
    above = []
    require(role["base"] == role["number"] and role["role_level"] == 1, "not a fresh level-one role")
    for name, level, source in role["learned"]:
        require(source == "Skill.initial" and level == 1, "unrecognized initial source")
        skill = db.execute("""SELECT DISTINCT OwnerClassType,UsableClassTypeList,SkillDetailInfo_MinLevelToLearn
                            FROM Skill WHERE Id=?""", (name,)).fetchall()
        require(len(skill) == 1, "ambiguous static skill")
        owner, usable, threshold = skill[0]
        require(owner == cls["code"] or cls["code"] in (usable or "").split("|"), "wrong class")
        minimum = int(threshold)
        if minimum <= role["role_level"]:
            continue
        query = "SELECT slot FROM promotion_default_quick_slot WHERE class_id=? AND skill_id=?"
        slots = db.execute(query, (cls["code"], name)).fetchall()
        require(len(slots) == 1, "no explicit default quick slot for above-level candidate")
        above.append(dict(skill=name, learn_minimum=minimum, slot=slots[0][0], in_defaults=name in cls["defaults"],
                          uses=sum(s["skill"] == name for s in role["casts"])))
    return above


def review_batch(root, build, tag, catalog, gear, flags):
    folder = root / "runs/social" / tag
    require(folder.resolve(strict=True) == folder, "foreign test result")
    result = load(folder / "verified.json")
    run, cleanup = check_evidence(folder.parent, folder, build, catalog)
    require(result["evidence_sha256"] == file_hash(folder / "combat.json"), "changed observation")
    require((run["pid"], run["jar"], cleanup) == (result["pid"], result["jar"], result["cleanup"]),
            "wrong test process")
    require(run["roster_size"] == len(run["roles"]), "unregistered roles")
    require(run["trials"] == sum(x["path"] == "trial" for x in run["roles"]), "wrong transfer count")
    require(run["actor_source"] and run["observe60"], "incomplete role metadata")
    require(result["npc_classification"] == verify_entities(root, run), "NPC source drift")
    checked = json.loads(json.dumps(validate(run, catalog, gear, flags), allow_nan=False))
    require(all(result[key] == val for key, val in checked.items()), "out of date verification")
    return run, result, file_hash(folder / "verified.json")


def group(whole, extra, rules):
    require(whole["jar"] == extra["jar"] and whole["seed"] == extra["seed"], "different builds or seeds")
    require(whole["keys"] == list(range(1, 33)) and extra["keys"] == rules["on_both"], "unexpected groups")
    require("dual_rules" not in whole and "dual_rules" in extra, "alternate batch missing")
    selected = {}
    for data in (whole, extra):
        for role in data["roles"]:
            index = role["number"], role["path"]
            require(index not in selected, "duplicate role path")
            selected[index] = role
    expected = {(k, "create") for k in rules["direct"]}
    expected.update((k, "trial") for k in rules["quest_targets"])
    expected.update((k, "synthetic_identity") for k in rules["neither"])
    require(set(selected) == expected, "not the entire authorized path set")
    return selected


def describe(db, joined, catalog, rules):
    result = []
    for (number, path), role in sorted(joined.items()):
        spec = catalog["classes"][number]
        info = rules["roster"][number]
        require(role["code"] == spec["code"] == info["code"], "different role class")
        counted = path in ("create", "trial")
        row = dict(number=number, code=role["code"], path=path, observed_registered_path=counted,
                   starting_fixture=role.get("fixture"), active_learned=len(role["learned"]),
                   inputs=len(role["casts"]), contacts=sum("contact" in x for x in role["casts"]),
                   debit=sum(x["projected_cost"] for x in role["casts"]))
        if path == "trial":
            row["promotion"] = trial_proof(db, info, role, spec)
        elif path == "create":
            row["above_learning_minimum"] = direct_skills(db, role, spec)
        else:
            require(number == 15 and "trial" not in role, "unexpected class substitute")
        result.append(row)
    return result


def challenge(db, grouped, catalog, rules):
    source = grouped[19, "trial"]
    seen = []
    for key, replacement in (
            ("quest", grouped[20, "trial"]["trial"]["quest"]), ("stage", ""), ("trainer", ""),
            ("mentor", "spawned"), ("grants", 1), ("transition", []), ("receipts", [])):
        damaged = deepcopy(source)
        damaged["trial"][key] = replacement
        try:
            trial_proof(db, rules["roster"][19], damaged, catalog["classes"][19])
        except ValueError:
            seen.append(key)
        else:
            raise ValueError("forged promotion accepted: " + key)
    return seen


def summarize(rows):
    original = [x for x in rows if x["observed_registered_path"]]
    trials = [x for x in rows if x["path"] == "trial"]
    starts = []
    for item in original:
        starts.extend(item.get("above_learning_minimum", []))
    return dict(registered_class_count=len({x["number"] for x in original}),
                by_path=Counter(x["path"] for x in rows), registered_inputs=sum(x["inputs"] for x in original),
                registered_contacts=sum(x["contacts"] for x in original),
                promotion_skill_rows=sum(x["promotion"]["grants_count"] for x in trials),
                castable_trial_learned=sum(x["active_learned"] for x in trials),
                registered_trial_inputs=sum(x["inputs"] for x in trials),
                trial_mentors=Counter(x["promotion"]["origin"]["route"] for x in trials),
                direct_early_slot_count=len(starts), direct_early_slot_inputs=sum(x["uses"] for x in starts))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("build")
    parser.add_argument("full")
    parser.add_argument("overlap")
    args = parser.parse_args()
    require(re.fullmatch(r"combat-build-\d{2}", args.build) and args.full != args.overlap, "invalid pair")
    for tag in (args.full, args.overlap):
        require(re.fullmatch(r"combat-minute\d{2}", tag), "invalid observation name")
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    sys.path.insert(0, str(root / "server/server-source/tools"))
    rules = audit(root)
    catalog = static_catalog(root)
    gear = source_rows(root, catalog)
    flags = target_flags(root)
    parameters = catalog, gear, flags
    first, base, first_sha = review_batch(root, args.build, args.full, *parameters)
    extra, other, second_sha = review_batch(root, args.build, args.overlap, *parameters)
    paired = group(first, extra, rules)
    path = root / "runs/static-only.db"
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        rows = describe(db, paired, catalog, rules)
        negatives = challenge(db, paired, catalog, rules)
    scope = ["Separate synthetic rosters; overlap is measured twice, counted once.",
             "Promotions start at synthetic Lv15/SP40, not a full leveling run.",
             "The identity without a legal creation path is excluded from registered coverage.",
             "Counts match static defaults; only filtered learned skills have per-skill live evidence.",
             "Learning minima are not proven equipment or cast prohibitions. No skill changes are made."]
    result = dict(jar=first["jar"], batches={args.full:first_sha, args.overlap:second_sha},
                  pids=[base["pid"], other["pid"]], summary=summarize(rows), paths=rows,
                  rejected=negatives, scope=scope)
    print(json.dumps(result, indent=2, ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    main()
