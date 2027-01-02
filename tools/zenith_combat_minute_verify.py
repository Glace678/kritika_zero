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
TOTAL_FIELDS = (
    "inputs", "confirmed", "paid", "free", "debits", "hp_receipts", "hp_decreases",
    "actual_hp_loss", "wire_hp_loss", "server_amount_including_overkill", "air_casts",
)


def target_flags(root):
    from zenith_combat_catalog import Resources
    from zenith_combat_frames import extra_skill_fields
    db = root / "runs/static-only.db"
    resources = Resources(root / "runtime/Resource/Common/Database")
    with closing(sqlite3.connect(db.as_uri() + "?mode=ro&immutable=1", uri=True)) as source:
        skills = extra_skill_fields(resources, source)
        rows = source.execute("""SELECT Id,SkillDetailInfo_ConsumeMp FROM Skill
                                 WHERE src_file LIKE 'Skill/%'""")
        for name, raw in rows:
            skills[name]["mana_raw"] = raw
        return skills


def verify_entities(root, run):
    db = root / "runs/static-only.db"
    allowed, origins = {}, {}
    with closing(sqlite3.connect(db.as_uri() + "?mode=ro&immutable=1", uri=True)) as source:
        for role in run["roles"]:
            verify_spawns(role, allowed, origins, source)
    return allowed


def verify_spawns(role, allowed, origins, source):
    for event in role["spawns"]:
        npc = event["npc"]
        if fixed_actor(source, role, event):
            allowed["fixed:" + npc] = False
            continue
        if npc not in allowed:
            allowed[npc] = is_hostile(source, npc)
        require(event["hostile"] == (allowed[npc] and event["born"] > 0), "untrusted target")
        if event["kind"] == "pop":
            room = role["stage"], event["sector"]
            if room not in origins:
                origins[room] = spawn_slots(source, room)
            require(origins[room].get(event["slot"]) == npc, "spawn name differs from sector")


def fixed_actor(source, role, event):
    # StageBusinessFrames.fixedNpcs sends zero-vital quest actors on the same 0x6D54 as real waves.
    if event["kind"] != "wave" or event["cap"] != 0 or event["born"] != 0:
        return False
    sql = """SELECT f.row_id FROM FixedNpc f JOIN FixedNpcInfo d ON d.Id=f.Id
             JOIN Sector s ON f._parent_table='Sector' AND f._parent_row_id=s.row_id
             JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=t.row_id
             WHERE t.Id=? AND s.Id=? AND f.Id=? AND t.src_file=f.src_file"""
    rows = source.execute(sql, (role["stage"], event["sector"], event["npc"])).fetchall()
    if not rows:
        return False
    require(len(rows) == 1 and not event["hostile"], "fixed actor is not an eligible enemy")
    return True


def spawn_slots(source, room):
    sql = """SELECT CAST(p._ordinal AS INTEGER),p.NpcId FROM PopInfo p
             JOIN Sector s ON p._parent_row_id=s.row_id
             JOIN StageInfo t ON s._parent_row_id=t.row_id
             WHERE t.Id=? AND s.Id=? AND p._parent_type='Apple::Sdb::Sector'"""
    pairs = source.execute(sql, room).fetchall()
    mapped = dict(pairs)
    require(len(mapped) == len(pairs), "ambiguous spawn slot")
    return mapped


def is_hostile(source, npc):
    sql = """SELECT RaceId,Ignorable,AiScript,HpGaugeLine FROM (
               SELECT n.RaceId,n.Ignorable,n.AiScript,n.HpGaugeLine,0 AS priority,n.row_id
               FROM Npc n WHERE n.Id=?
               UNION ALL
               SELECT n.RaceId,COALESCE(a.Ignorable,n.Ignorable),n.AiScript,n.HpGaugeLine,1 AS priority,n.row_id
               FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId WHERE a.Id=?
             ) ORDER BY priority,row_id LIMIT 1"""
    row = source.execute(sql, (npc, npc)).fetchone()
    require(row, "NPC definition not found")
    race, ignored, script, gauge = row
    return (race != "Destructibleobject" and str(ignored).lower() not in ("1", "true")
            and (script not in ("AI_Dummy", "AI_Object") or bool(gauge)))


def zero_or_conditional(role, catalog, flags):
    free = {}
    scripts = {}
    for entry in role["casts"]:
        key = entry["skill"]
        fields = flags[key]
        raw = fields["mana_raw"]
        require(float(raw) == catalog["skills"][key]["mana"], "static cost differs")
        if entry["projected_cost"] == 0:
            require(float(raw) == 0, "unexplained zero-cost acknowledgement")
            free[key] = dict(source=catalog["skills"][key]["file"], consume_mp=raw)
        if fields["SkillActivateCondition/Enable"].lower() == "true":
            scripts[key] = fields["SkillActivateCondition/ScriptFuncName"]
    return dict(zero_cost_sources=free, script_conditions_not_evaluated=scripts)


def verify_targeting(role):
    remaining = [item["born"] for item in role["spawns"]]
    for cast in role["casts"]:
        room = cast["sector"]
        choices = []
        for index, event in enumerate(role["spawns"]):
            if event["sector"] != room or not event["hostile"] or event["at_ns"] > cast["sent_ns"]:
                continue
            if remaining[index] > 0:
                choices.append((remaining[index], -event["actor"], index))
        require(len(choices) == cast["target_count"], "unexplained target count")
        require(bool(choices) == cast["target_requested"] == ("contact" in cast), "invented target")
        if choices:
            _, _, selected = max(choices)
            require(selected == cast["contact"]["birth"], "not highest HP among visible enemies")
            remaining[selected] = cast["contact"]["after"]


def verify_progression(role):
    from gameplay_e2e import wstr
    requests = role["requests"]
    waves = [e for e in role["events"] if "wave_request" in e]
    starts = 1 if role["number"] == 26 else 0
    list_wave = [event for event in requests if event["opcode"] == "0x59cb"]
    require(len(list_wave) == len(waves) + starts, "unpaired wave request")
    for record, command in zip(waves, list_wave[starts:], strict=True):
        body = bytes.fromhex(record["wave_request"])
        require(len(body) == 8 and digest(body) == command["payload_sha256"], "wave payload changed")
        require(record["opcode"] == "0xf8ec" and record["payload"] == record["wave_request"],
                "wave reply differs")
    keys = [event for event in role["events"] if "gate_request" in event]
    transfers = [event for event in requests if event["opcode"] == "0xd753"]
    sectors = role["sectors"]
    require(len(keys) == len(transfers) == len(sectors) - 1 and sectors[0]["id"] == "Sector01",
            "incorrect sector history")
    for index, (move, command) in enumerate(zip(keys, transfers, strict=True)):
        origin = sectors[index]["at_ns"]
        gate = move["gate_request"]
        require(command["payload_sha256"] == digest(wstr(gate)) and move["confirmed"], "wrong gate")
        require(move["destination"] == sectors[index + 1]["id"], "wrong destination")
        request = command["sent_ns"]
        require(any("gate" in e and origin <= e["at_ns"] < request for e in role["events"]),
                "sector transfer without gate")
    return dict(waves_admitted=len(list_wave), transitions=len(transfers))


def verify_window(role):
    events = role["events"]
    settlement = [x["at_ns"] for x in events if x.get("settled")]
    last = role["casts"][-1]
    if settlement:
        require(last["sent_ns"] < min(settlement) <= role["end_ns"], "input after settlement")
    tail = role["end_ns"] - last["ack_ns"]
    contacts = [cast["contact"] for cast in role["casts"] if "contact" in cast]
    require(all(hit["received_ns"] <= role["end_ns"] for hit in contacts), "post-window HP")
    for earlier, later in zip(role["casts"], role["casts"][1:]):
        ready = earlier["ack_ns"] + 2 * SECOND
        received = earlier.get("contact", {}).get("received_ns", earlier["ack_ns"])
        require(later["sent_ns"] >= ready and later["sent_ns"] > received, "overlap or unsafely short spacing")
    return dict(settled=bool(settlement), tail_after_last_mp_ns=tail, last_hp_ms=(
                (contacts[-1]["received_ns"] - role["begin_ns"]) / 1e6 if contacts else None))


def verify_entrance(role):
    if role["number"] != 26:
        return
    evidence = role["entrance"]
    definition = evidence["definition"]
    delay = definition["action_seconds"] + definition["next_seconds"]
    require(definition["guide"] == definition["first_wave_condition"] == "Tutorial_GuideView"
            and definition["next_action"] == "SelfDestroy" and abs(delay - 9.2) < 1e-8, "guide changed")
    require(not evidence["spontaneous_hp"] and evidence["observed_ns"] >= round(delay * SECOND), "guide wait")
    request = evidence["first_request"]
    require(request == "00" * 8 and evidence["first_reply"] == dict(opcode="0xf8ec", payload=request),
            "unconfirmed opening")
    initial = [spawn for spawn in role["spawns"] if spawn["at_ns"] <= role["begin_ns"]]
    require(sum(item["hostile"] for item in initial) == evidence["eligible"] > 0, "invalid wave size")
    require(evidence["wave_packets"] == [item["raw"] for item in initial if item["kind"] == "wave"],
            "unexpected opening enemies")
    command = next(row for row in role["requests"] if row["opcode"] == "0x59cb")
    require(command["payload_sha256"] == digest(bytes.fromhex(request))
            and role["stage_ns"] + evidence["observed_ns"] <= command["sent_ns"] < role["begin_ns"],
            "premature opening request")


def positive_panel(role):
    needed = ("MaxMp", "MaxHp", "AttackPower", "AttackSpeed")
    fields = {}
    maxima = []
    initial = False
    for data in role["panel_raw"]:
        raw = bytes.fromhex(data)
        owner, group, array, size = struct.unpack_from("<IHHI", raw)
        require((owner, group, array, len(raw)) == (role["serial"], 18230, 52878, 12 + 12 * size),
                "panel not owned or truncated")
        changes = dict(struct.iter_unpack("<Id", raw[12:]))
        fields.update(changes)
        maximum = changes.get(sdbm("maxmp"))
        if maximum is not None and (not maxima or maximum != maxima[-1]):
            maxima.append(maximum)
        if all(fields.get(sdbm(key.lower())) == role["panel"][key] for key in needed):
            require(all(role["panel"][key] > 0 for key in needed), "missing combat stat")
            initial = True
    require(initial, "initial displayed stats missing")
    recorded = [role["panel"]["MaxMp"]] + [e["maximum"] for e in role["events"] if "maximum" in e]
    require(maxima == recorded, "maximum MP changed without a corresponding 0x221A")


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
    require(sample["target_requested"] or needs[skill]["NeedTarget"] == "false", "missing mandatory target")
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


def initial_actor(role):
    from gameplay_e2e import op_hash16
    actor = role["actor"]
    scalar = bytes.fromhex(actor["scalar"])
    require(len(scalar) == 44 and actor["owner_matches"], "bad 0x1DD9 actor packet")
    level, tag = struct.unpack_from("<IH", scalar)
    hp, hp_cap = struct.unpack_from("<qq", scalar, 11)
    mana, cap = struct.unpack_from("<ii", scalar, 28)
    require(level == role["role_level"] == actor["level"] and tag == op_hash16("CollisionGroup"),
            "different 0x1DD9 actor level or collision marker")
    require(max(scalar[10], scalar[27]) <= 1 and 0 < hp == actor["hp"] <= hp_cap, "invalid health")
    require(0 <= mana == actor["mp"] <= cap == actor["cap"] == role["panel"]["MaxMp"],
            "unexpected initial 0x1DD9 resources")
    require(actor["serial"] == role["serial"] and actor["at_ns"] <= role["begin_ns"], "wrong 0x1DD9 actor")
    if "self_digest" in role:
        require(actor["sha256"] == role["self_digest"], "different selected actor bytes")
    return mana


def observe_mana(role, commands, catalog, needs):
    cooldowns = {}
    actor = "actor" in role
    expected_max = role["panel"]["MaxMp"]
    first = initial_actor(role) if actor else expected_max
    budget = first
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
    source = "actor_0x1dd9" if actor else "max_mp_reference"
    require(role["casts"][0]["baseline"] == source, "first cast baseline not labeled")
    return dict(confirmed=len(commands), paid=sum(charges.values()), free=sum(free.values()),
                paid_skills=dict(charges), zero_cost_skills=dict(free), debits=spent,
                first_reference=first, first_source=source, final_ack=budget, ambient=len(role["ambient"]))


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


def check_minute(role, catalog, equipment, flags, owner_hits, *, dual_trial=False):
    require(role.get("phase") == "observed" and not role.get("failure"), "role observation incomplete")
    require(not role["unconfirmed"] and role["all_mp_match"], "unconfirmed input")
    require(role["stage_ns"] <= role["begin_ns"] and role["end_ns"] <= role["finished_ns"], "bad endpoints")
    span = role["end_ns"] - role["begin_ns"]
    require(span >= 60 * SECOND, "shortened observation window")
    verify_entrance(role)
    check_actor(role, catalog, equipment, dual_trial=dual_trial)
    gear = check_gear(role, equipment)
    positive_panel(role)
    commands = [x for x in role["requests"] if x["opcode"] == "0xa99e"]
    require(len(commands) > 0 and len(commands) == len(role["casts"]), "missing input or response")
    mana = observe_mana(role, commands, catalog, flags)
    hp = observe_hp(role, owner_hits)
    verify_targeting(role)
    gates = verify_progression(role)
    timing = verify_window(role)
    notes = zero_or_conditional(role, catalog, flags)
    return dict(number=role["number"], code=role["code"], path=role["path"], starter_row=gear["row"],
                level=role["role_level"], attack=role["panel"]["AttackPower"], duration_ns=span,
                first_ms=(commands[0]["sent_ns"] - role["begin_ns"]) / 1e6,
                last_ms=(commands[-1]["sent_ns"] - role["begin_ns"]) / 1e6,
                stage=role["stage"], sectors=[x["id"] for x in role["sectors"]], inputs=len(commands),
                events=role["events"], stops=role["stops"], **timing, **gates, **notes, **mana, **hp)


def summarize_results(result):
    totals = {field: 0 for field in TOTAL_FIELDS}
    settled = 0
    no_cost = []
    scripts = set()
    partitions = Counter()
    first = result[0]
    min_last = max_last = first["last_ms"]
    shortest = longest = first["duration_ns"]
    largest = first["maximum_target_hp"]
    for row in result:
        for field in TOTAL_FIELDS:
            totals[field] += row[field]
        settled += row["settled"]
        if not row["paid"]:
            no_cost.append(row["number"])
        scripts.update(row["script_conditions_not_evaluated"])
        partitions[row["path"]] += 1
        last_ms = row["last_ms"]
        min_last = min(min_last, last_ms)
        max_last = max(max_last, last_ms)
        duration_ns = row["duration_ns"]
        shortest = min(shortest, duration_ns)
        longest = max(longest, duration_ns)
        largest = max(largest, row["maximum_target_hp"])
    script_uses = 0
    if scripts:
        script_uses = sum(
            row["paid_skills"].get(name, 0) + row["zero_cost_skills"].get(name, 0)
            for row in result
            for name in scripts
        )
    return dict(totals=totals, settled=settled, observed_no_cost_only=no_cost,
                unverified_script_skills=sorted(scripts), unverified_script_inputs=script_uses,
                last_input_ms_range=[min_last, max_last], partitions=dict(partitions),
                shortest_ns=shortest, longest_ns=longest, largest_target=largest)


def validate(run, catalog, equipment, flags):
    require(run["observe60"] and run["exit"] == 0 and run["verified_log"], "missing live process proof")
    require(not run["rejections"] and not any(n for k, n in run["alerts"].items() if k != " WARN "),
            "server refusal or exception")
    roles = run["roles"]
    require(all(("actor" in row) == ("actor_source" in run) for row in roles), "incomplete actor evidence")
    require(0 < len(roles) == len(set(run["keys"])) and set(run["keys"]) <= set(catalog["classes"]),
            "empty, duplicate or unknown class")
    require(sorted(run["keys"]) == [item["number"] for item in roles], "roster mismatch")
    dual = "dual_rules" in run
    require(dual == ("dual_sources" in run), "incomplete dual rules")
    if dual:
        require(run["keys"] == [19, 20, 21] and run["roster_size"] == run["trials"] == 3,
                "expected all registered alternate journeys")
    by_owner = defaultdict(list)
    for hit in run["hits"]:
        by_owner[hit["serial"]].append(hit)
    serials = {x["serial"] for x in roles}
    require(len(serials) == len({x["cid"] for x in roles}) == len(roles), "reused actor")
    require(serials == set(by_owner), "unmatched server damage trace")
    result = []
    unconfirmed = 0
    for role in roles:
        unconfirmed += len(role["unconfirmed"])
        row = check_minute(role, catalog, equipment, flags, by_owner[role["serial"]], dual_trial=dual)
        result.append(row)
    summary = summarize_results(result)
    return dict(count=len(result), roles=result, totals=summary["totals"], full_roster=len(roles) == 32,
                settled=summary["settled"], observed_no_cost_only=summary["observed_no_cost_only"],
                unverified_script_skills=summary["unverified_script_skills"],
                unverified_script_inputs=summary["unverified_script_inputs"],
                last_input_ms_range=summary["last_input_ms_range"], rejections=run["rejections"],
                unconfirmed=unconfirmed, partitions=summary["partitions"],
                shortest_ns=summary["shortest_ns"], longest_ns=summary["longest_ns"],
                largest_target=summary["largest_target"],
                interpretation="independent tutorial observation windows, not continuous rotation or boss DPS")


def corruptions(run):
    role = run["roles"][0]
    cast0 = role["casts"][0]
    first = ("roles", 0)
    sample = first + ("casts", 0)
    contact = sample + ("contact",)
    yield "window_under_sixty_seconds", first + ("end_ns",), role["begin_ns"] + 60 * SECOND - 1
    yield "cast_not_authorized", first + ("learned",), []
    yield "duplicated_roster", ("keys",), run["keys"] + [role["number"]]
    yield "post_window_contact", contact + ("received_ns",), role["end_ns"] + 1
    yield "unobserved_reference", sample + ("baseline",), "prior_ack"
    if "actor" in role:
        yield "bad_initial_actor", first + ("actor", "serial"), -1
        yield "mutated_initial_mp", first + ("actor", "mp"), role["actor"]["mp"] + 1
        yield "unbound_actor_payload", first + ("actor", "sha256"), "00" * 32
        yield "unbound_actor_resource", first + ("actor", "scalar"), "00" * 44
    yield "false_mp_replenishment", sample + ("before",), cast0["before"] + 1
    yield "unmatched_zero_cost", sample + ("projected_cost",), cast0["projected_cost"] + 1
    yield "invalid_mp_receipt", sample + ("reply",), "00" * 24
    yield "different_skill_request", sample + ("request",), "00" * 18
    yield "changed_target_hp", contact + ("after",), cast0["contact"]["after"] + 1
    yield "wrong_damage_actor", ("hits", 0, "serial"), -1
    yield "missing_damage_trace", ("hits",), run["hits"][:-1]
    yield "unconfirmed_skill", first + ("unconfirmed",), [{"kind": "mp_missing_or_mismatch"}]
    yield "connection_reset", ("alerts", "Connection reset"), 1
    yield "missing_mp_cap", first + ("panel_raw",), []
    yield "wrong_visible_target_count", sample + ("target_count",), cast0["target_count"] + 1
    yield "invented_visible_enemy", sample + ("target_requested",), False
    yield "enemy_guide", first + ("spawns", cast0["contact"]["birth"], "npc"), "Tutorial_GuideView"
    if "dual_rules" in run:
        yield "invented_direct_create", first + ("path",), "create"
        yield "wrong_origin_class", first + ("base",), 1
        yield "wrong_trainer", first + ("trial", "trainer"), ""
        yield "wrong_trial_quest", first + ("trial", "quest"), run["roles"][1]["trial"]["quest"]
        yield "fabricated_grant", first + ("trial", "grants"), 0
        yield "absent_class_notice", first + ("trial", "confirmation"), ""
        yield "wrong_completion", first + ("trial", "requests", -1, "payload_sha256"), "00" * 32
        yield "missing_transfer", ("trials",), 2
    if len(run["roles"]) > 1:
        other = run["roles"][1]["casts"][0]
        yield "cross_role_mp", sample + ("reply",), other["reply"]
        yield "cross_role_hp", contact + ("reply",), other["contact"]["reply"]
    for index, item in enumerate(run["roles"]):
        if item["number"] == 26:
            yield "guide_wait_short", ("roles", index, "entrance", "observed_ns"), 9 * SECOND
            yield "missing_wave", ("roles", index, "entrance", "wave_packets"), []
        if item["number"] == 15:
            yield "invented_promotion", ("roles", index, "path"), "trial"


def negative_checks(run, catalog, gear, flags):
    rejected = []
    for reason, path, value in corruptions(run):
        altered = deepcopy(run)
        current = altered
        for field in path[:-1]:
            current = current[field]
        current[path[-1]] = value
        try:
            validate(altered, catalog, gear, flags)
        except ValueError:
            rejected.append(reason)
        else:
            raise ValueError("admitted false evidence: " + reason)
    role = run["roles"][0]
    sample = role["casts"][0]
    first = next(row for row in role["requests"] if row["opcode"] == "0xa99e")
    future = {sample["skill"]: sample["sent_ns"] + 1}
    try:
        verify_cast(role, sample, first, catalog, flags, future)
    except ValueError as exc:
        require("cooldown" in str(exc), "test did not reach reuse check")
        rejected.append("cooldown_one_ns_short")
    else:
        raise ValueError("admitted premature reuse")
    return rejected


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
    if "actor_source" in run:
        require(file_hash(producers / "zenith_combat_clear.py") == run["actor_source"], "actor parser changed")
    if "dual_rules" in run:
        for key, name in (("dual_rules", "dual"), ("dual_sources", "paths")):
            require(file_hash(producers / ("zenith_combat_" + name + ".py")) == run[key], "dual module changed")
    verified_npcs = verify_entities(root, run)
    report = validate(run, catalog, equipment, flags)
    report["npc_classification"] = verified_npcs
    report["reviewer_sha256"] = file_hash(Path(__file__))
    report["notes"] = [
        ("First MP basis is the selected actor's 0x1DD9 current MP; later debits use previous receipts."
         if "actor_source" in run else "First MP basis is displayed MaxMp; later debits use previous receipts."),
        "An unverified script condition means accepted here, not guaranteed by native animation or script.",
        "Raw server damage includes overkill. Actual HP loss uses paired HP receipts and server logs.",
        "Tutorial stages are different; first-entry panels and levels are not normalized.",
        "A 60-second window can include no target, insufficient mana, cooldown, or time after settlement."
    ]
    report["negative_checks"] = negative_checks(run, catalog, equipment, flags)
    report.update(pid=run["pid"], jar=run["jar"], evidence_sha256=file_hash(work / "combat.json"),
                  cleanup=cleanup, headroom=run["headroom"], alerts=run["alerts"])
    print(json.dumps(report, indent=2, ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    main()
