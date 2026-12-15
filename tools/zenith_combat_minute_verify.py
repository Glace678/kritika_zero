# 【模块职责】复核每个 60 秒观察窗的真实时长、施法确认、扣蓝、冷却、首发与波次目标、实际 HP 损失。
# 【上游入口与下游输出】只读取已完成回环的脱敏业务记录、关联日志及白名单静态表，输出逐职业报告。
# 【线程模型与不变量】单线程复核，所有服务器扣血记录与角色及目标顺序一一对应，未确认不得并入命中。
# 【安全修改指南（供人类与轻量 AI 阅读）】教学场景、非同级面板，禁止把空施法或溢出伤害计入 Boss DPS。

import argparse
from collections import Counter, defaultdict
from contextlib import closing
from copy import deepcopy
import json
import math
import os
from pathlib import Path
import re
import sqlite3
import struct
import sys

from zenith_combat_catalog import file_hash, require, sdbm, static_catalog
from zenith_combat_verify import (check_actor, check_evidence, check_gear, digest,
                                  source_rows)


SECOND = 1_000_000_000


def target_flags(root):
    db = root / "runs/static-only.db"
    with closing(sqlite3.connect(db.as_uri() + "?mode=ro&immutable=1", uri=True)) as source:
        return dict(source.execute("SELECT Id, NeedTarget FROM Skill WHERE src_file LIKE 'Skill/%'"))


def positive_panel(role):
    needed = ("MaxMp", "MaxHp", "AttackPower", "AttackSpeed")
    fields = {}
    for data in role["panel_raw"]:
        raw = bytes.fromhex(data)
        owner, group, array, size = struct.unpack_from("<IHHI", raw)
        require((owner, group, array, len(raw)) == (role["serial"], 18230, 52878, 12 + 12 * size),
                "panel not owned or truncated")
        fields.update(struct.iter_unpack("<Id", raw[12:]))
        if all(fields.get(sdbm(key.lower())) == role["panel"][key] for key in needed):
            require(all(role["panel"][key] > 0 for key in needed), "missing combat stat")
            return
    raise ValueError("initial displayed stats missing")


def check_births(role):
    from gameplay_e2e import parse_spawn_npcs
    born = []
    for event in role["spawns"]:
        body = bytes.fromhex(event["raw"])
        opcode = 0xF704 if event["kind"] == "pop" else 0x6D54
        [(kind, actor, slot, cap, hp, name)] = parse_spawn_npcs([(opcode, body)])
        require((kind, actor, slot, cap, hp) == (event["kind"], event["actor"], event["slot"],
                                               event["cap"], event["born"]), "spawn differs")
        require((not name or name == event["npc"]) and 0 <= hp <= cap, "invalid NPC")
        if event["hostile"]:
            require(event["npc"] != "Tutorial_GuideView" and hp > 0, "script object used as enemy")
        born.append(hp)
    return born


def health_wire(value):
    return max(1, int(value)) if value > 0 else 0


def verify_contact(role, cast, hit, command, server, remaining):
    entry = hit["birth"]
    birth = role["spawns"][entry]
    require(birth["hostile"] and birth["sector"] == hit["sector"] == cast["sector"]
            and birth["npc"] == hit["npc"] and birth["actor"] == hit["actor"], "foreign victim")
    require(0 < hit["before"] == remaining[entry] <= birth["cap"], "reused a dead target")
    require(cast["ack_ns"] < hit["sent_ns"] == command["sent_ns"] < hit["received_ns"], "wrong contact order")
    request = bytes.fromhex(hit["request"])
    require(len(request) == 117 and command["payload_sha256"] == digest(request), "contact payload")
    require(struct.unpack_from("<II", request, 16) == (hit["actor"], role["serial"]), "wrong contact owner")
    victim, hp, changed, _, source, _ = struct.unpack("<IQBBII", bytes.fromhex(hit["reply"]))
    require((victim, source, changed) == (hit["actor"], role["serial"], 1), "incorrect HP receiver")
    require(server["actor"] == victim and server["serial"] == source and server["cap"] == birth["cap"],
            "different trace actors")
    require(hit["before"] == health_wire(server["before"])
            and hp == hit["after"] == health_wire(server["after"]), "server health differs")
    require(server["before"] >= server["after"] == server["hp"] >= 0 and server["damage"] >= 0,
            "non-decreasing-health contract broken")
    delta = server["before"] - server["after"]
    require(delta <= server["damage"] + 1.000001, "impossible actual HP decrease")
    remaining[entry] = hp
    return delta


def verify_cast(role, sample, command, catalog, needs, cooldowns):
    from gameplay_e2e import op_hash16
    skill = sample["skill"]
    number = role["number"]
    declared = catalog["skills"][skill]
    require(skill in catalog["classes"][number]["candidates"] and 0 < sample["level"] <= declared["maximum"],
            "skill not available to actor")
    require([skill, sample["level"], sample["source"]] in role["learned"], "skill not learned")
    require(sample["target_requested"] or needs[skill] == "false", "missing mandatory target")
    data = struct.pack("<IHHIHf", sdbm(skill), op_hash16("Param"), op_hash16("associative_array"), 0, 0, 0.)
    require(bytes.fromhex(sample["request"]) == data and command["payload_sha256"] == digest(data),
            "unsigned evidence pairing mismatch")
    now = sample["sent_ns"]
    require(now == command["sent_ns"] and role["begin_ns"] <= now < sample["ack_ns"] <= role["end_ns"],
            "receipt not in observation period")
    require(now >= cooldowns.get(skill, 0), "reused before true cooldown")
    cooldowns[skill] = sample["ack_ns"] + math.ceil(declared["cooldown"] * SECOND)
    body = bytes.fromhex(sample["reply"])
    serial, field, group, count, key, after = struct.unpack("<IHHIId", body)
    require((serial, field, group, count, key) == (role["serial"], 18230, 52878, 1, sdbm("mp")),
            "ambient status cannot be counted")
    mana = declared["mana"]
    debit = math.ceil(mana * sample["maximum"] if mana <= 1 else mana)
    require(sample["projected_cost"] == debit and sample["cost_matches"] and after >= 0
            and sample["before"] - debit == after == sample["after"], "unmatched MP")
    return debit


def observe_mana(role, commands, catalog, needs):
    cooldowns = {}
    first = role["panel"]["MaxMp"]
    budget = first
    expected_max = first
    spent, free, charges = 0, Counter(), Counter()
    previous = role["begin_ns"] - 1
    events = [item for item in role["events"] if "maximum" in item]
    for cast, command in zip(role["casts"], commands, strict=True):
        now = cast["sent_ns"]
        require(previous < now, "duplicate or overlapping skill")
        changes = [event for event in events if previous < event["at_ns"] < now]
        updates = [item for item in role["ambient"] if previous < item["at_ns"] < now]
        for event in sorted(changes + updates, key=lambda x: x["at_ns"]):
            if "maximum" in event:
                expected_max = event["maximum"]
                budget = min(budget, expected_max)
            else:
                budget = event["mana"]
        require(cast["maximum"] == expected_max and cast["before"] == budget, "unexplained MP change")
        cost = verify_cast(role, cast, command, catalog, needs, cooldowns)
        spent += cost
        stats = charges if cost else free
        stats[cast["skill"]] += 1
        budget = cast["after"]
        previous = cast["ack_ns"]
    require(role["casts"][0]["baseline"] == "max_mp_reference", "first cast baseline not labeled")
    return dict(confirmed=len(commands), paid=sum(charges.values()), free=sum(free.values()),
                paid_skills=dict(charges), zero_cost_skills=dict(free), debits=spent,
                first_reference=first, final_ack=budget, ambient=len(role["ambient"]))


def observe_hp(role, hits):
    remaining = check_births(role)
    contacts = [x for x in role["casts"] if "contact" in x]
    commands = [x for x in role["requests"] if x["opcode"] == "0xa6b8"]
    require(len(contacts) == len(hits) == len(commands) > 0, "unmatched damage record")
    losses, caps, wire_losses, logged = [], [], [], []
    for cast, command, server in zip(contacts, commands, hits, strict=True):
        hit = cast["contact"]
        losses.append(verify_contact(role, cast, hit, command, server, remaining))
        caps.append(hit["cap"])
        wire_losses.append(hit["before"] - hit["after"])
        logged.append(server["damage"])
    return dict(hp_receipts=len(hits), hp_decreases=sum(x > 0 for x in losses),
                actual_hp_loss=math.fsum(losses), wire_hp_loss=sum(wire_losses), maximum_target_hp=max(caps),
                server_amount_including_overkill=sum(logged), air_casts=len(role["casts"]) - len(contacts),
                target_names=sorted({x["contact"]["npc"] for x in contacts}))


def check_minute(role, catalog, equipment, flags, owner_hits):
    require(role.get("phase") == "observed" and not role.get("failure"), "role observation incomplete")
    require(not role["unconfirmed"] and role["all_mp_match"], "unconfirmed input")
    require(role["stage_ns"] <= role["begin_ns"] and role["end_ns"] <= role["finished_ns"], "bad endpoints")
    span = role["end_ns"] - role["begin_ns"]
    require(span >= 60 * SECOND, "shortened observation window")
    check_actor(role, catalog, equipment)
    gear = check_gear(role, equipment)
    positive_panel(role)
    commands = [x for x in role["requests"] if x["opcode"] == "0xa99e"]
    require(len(commands) > 0 and len(commands) == len(role["casts"]), "missing input or response")
    mana = observe_mana(role, commands, catalog, flags)
    hp = observe_hp(role, owner_hits)
    return dict(number=role["number"], code=role["code"], path=role["path"], starter_row=gear["row"],
                level=role["role_level"], attack=role["panel"]["AttackPower"], duration_ns=span,
                first_ms=(commands[0]["sent_ns"] - role["begin_ns"]) / 1e6,
                last_ms=(commands[-1]["sent_ns"] - role["begin_ns"]) / 1e6,
                stage=role["stage"], sectors=[x["id"] for x in role["sectors"]], inputs=len(commands),
                events=role["events"], stops=role["stops"], **mana, **hp)


def validate(run, catalog, equipment, flags):
    require(run["observe60"] and run["exit"] == 0 and run["verified_log"], "missing live process proof")
    require(not run["rejections"] and not any(n for k, n in run["alerts"].items() if k != " WARN "),
            "server refusal or exception")
    roles = run["roles"]
    require(sorted(run["keys"]) == [item["number"] for item in roles], "roster mismatch")
    by_owner = defaultdict(list)
    for hit in run["hits"]:
        by_owner[hit["serial"]].append(hit)
    serials = {x["serial"] for x in roles}
    require(len(serials) == len({x["cid"] for x in roles}) == len(roles), "reused actor")
    require(serials == set(by_owner), "unmatched server damage trace")
    result = []
    for role in roles:
        row = check_minute(role, catalog, equipment, flags, by_owner[role["serial"]])
        result.append(row)
    totals = {}
    for field in ("inputs", "confirmed", "paid", "free", "debits", "hp_receipts", "hp_decreases",
                  "actual_hp_loss", "wire_hp_loss", "server_amount_including_overkill", "air_casts"):
        totals[field] = sum(row[field] for row in result)
    return dict(count=len(result), roles=result, totals=totals,
                partitions=dict(Counter(row["path"] for row in result)),
                shortest_ns=min(row["duration_ns"] for row in result),
                longest_ns=max(row["duration_ns"] for row in result),
                largest_target=max(row["maximum_target_hp"] for row in result),
                interpretation="independent tutorial observation windows, not continuous rotation or boss DPS")


def main():
    parser = argparse.ArgumentParser(description="Audit local tutorial windows with no live account access.")
    parser.add_argument("build")
    parser.add_argument("tag")
    args = parser.parse_args()
    require(re.fullmatch(r"combat-build-\d{2}", args.build) and re.fullmatch(r"combat-minute\d{2}", args.tag),
            "invalid run")
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    base = root / "runs/social"
    work = base / args.tag
    require(work.resolve(strict=True) == work and root / "server/tools" == Path(__file__).resolve().parent,
            "foreign run")
    sys.path.insert(0, str(root / "server/server-source/tools"))
    catalog = static_catalog(root)
    equipment = source_rows(root, catalog)
    flags = target_flags(root)
    run, cleanup = check_evidence(base, work, args.build, catalog)
    originals = work / "script-version"
    producers = originals if originals.is_dir() else Path(__file__).resolve().parent
    for key, name in (("observer", "observe"), ("opening_module", "opening")):
        require(file_hash(producers / ("zenith_combat_" + name + ".py")) == run[key], "producer changed")
    report = validate(run, catalog, equipment, flags)
    report.update(pid=run["pid"], jar=run["jar"], evidence_sha256=file_hash(work / "combat.json"),
                  cleanup=cleanup, headroom=run["headroom"], alerts=run["alerts"])
    print(json.dumps(report, indent=2, ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    main()
