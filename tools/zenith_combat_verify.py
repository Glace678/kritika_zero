# 【模块职责】独立反解 32 职业签名回环业务记录；MP、真实目标 HP、服务端截断伤害分别核验。
# 【上游入口与下游输出】仅校验已结束的合成运行；静态白名单、XML、主槽行、回执和日志交叉取证。
# 【线程模型与不变量】离线单线程，拒绝跨角色、跨回合、遗失回执、重复记账和用回复数量代替 DPS。
# 【安全修改指南（供人类与轻量 AI 阅读）】仅使用脱敏过的业务字段。不得由暴击随机数、溢出伤害反推技能占比。

import argparse
from collections import Counter
from contextlib import closing
from copy import deepcopy
from hashlib import sha256
import json
import math
import os
from pathlib import Path
import re
import sqlite3
import struct
import sys

from zenith_combat_catalog import Resources, file_hash, require, sdbm, static_catalog
from zenith_combat_loopback import read_log


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def digest(data):
    return sha256(data).hexdigest()


def source_rows(root, catalog):
    xml = Resources(root / "runtime/Resource/Common/Database")
    db_path = root / "runs/static-only.db"
    expected = {}
    with closing(sqlite3.connect(db_path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        genders = dict(db.execute("SELECT class_type, CAST(gender AS INTEGER)-1 FROM class_template"))
        by_code = {info["code"]: number for number, info in catalog["classes"].items()}
        for number, info in catalog["classes"].items():
            if not info["direct"]:
                continue
            entry = xml.xml(info["file"]).find("Class/item")
            slots = entry.findall("DefaultEquipment/item")
            [slot] = [s for s in slots if s.find("key").get("value") == "MAIN_WEAPON"]
            name = slot.find("value/key").get("value")
            sql = "SELECT row_id,ItemLevel,EquipInfo_LimitLevel FROM ItemInfo WHERE Id=?"
            [(row, level, allowed)] = db.execute(sql, (name,))
            require(level == "1" and re.fullmatch(r"\(\s*1\s*,\s*[1-9]\d*\s*\)", allowed), "bad starter")
            stale = list(db.execute("""SELECT e.class_type,e.class_code,e.item_id,i.row_id,i.ItemLevel
                       FROM class_default_equipment e JOIN ItemInfo i ON i.Id=e.item_id
                       WHERE e.class_code=? AND e.slot='MAIN_WEAPON' ORDER BY e.rowid""", (info["code"],)))
            expected[number] = dict(row=row, id=name, level=level, allowed=allowed,
                                    gender=genders[by_code[info["root"]]], legacy=stale)
    return expected


def check_gear(role, expected):
    gear = expected[role["base"]]
    for phase in ("created", "selected"):
        [slot] = role[phase + "_main"]
        require(slot["source"] == "new-character", "not a starter")
        require(all(slot[key] == gear[key] for key in ("id", "row", "level", "allowed")), "wrong starter slot")
        matches = [item for item in role[phase + "_gear"] if item["id"] == slot["id"]]
        require(len(matches) == 1 and matches[0]["row"] == slot["row"] and matches[0]["enhance"] == 0,
                "wrong inventory projection")
    return gear


def check_actor(role, catalog, expected, *, dual_trial=False):
    from gameplay_e2e import build_create_player, wstr
    from local_qa import fixture_name
    number, base = role["number"], role["base"]
    cls = catalog["classes"][number]
    allowed = "create" if cls["direct"] else "trial"
    if dual_trial:
        from zenith_combat_dual import confirm
        require(cls["direct"] and number in (19, 20, 21) and base == 18, "unregistered dual class")
        confirm(role)
        allowed = "trial"
    if number == 15:
        allowed = "synthetic_identity"
    require(role["path"] == allowed and role["code"] == cls["code"], "incorrect class path")
    base_class = catalog["classes"][base]
    require(base_class["direct"] and role["first"], "invalid class or stage selection")
    require((base == number) if allowed == "create" else (base_class["code"] == cls["root"]), "bad parent")
    name = fixture_name(9200 + number)
    create = role["create"]["request"]
    body = build_create_player(name, expected[base]["gender"], base)
    require(create["opcode"] == "0xcc17" and create["payload_sha256"] == digest(body), "creation mismatch")
    require(len(role["select"]) == 1 + int(allowed == "trial"), "selection count")
    for selection in role["select"]:
        require([x["opcode"] for x in selection] == ["0x8caf", "0x67ee"], "missing selection")
        require(selection[0]["payload_sha256"] == digest(wstr(name)), "wrong selected player")
    if allowed == "trial":
        validate_trial(role, base_class["code"], name)
    else:
        require("trial" not in role, "not a quest promotion")
    if allowed == "create":
        require("fixture" not in role and role["role_level"] == 1, "direct fixture altered")
    else:
        identity = number if allowed == "synthetic_identity" else base
        require(role["fixture"] == dict(level=15, sp=40, identity=identity), "improper fixture")
    require(role["serial"] > 0 and role["cid"] > 0 and role["finished_ns"] > role["stage_ns"]
            > role["selection_ns"] > role["registered_from_ns"], "invalid chronology")


def validate_trial(role, source, name):
    from gameplay_e2e import wstr
    trial = role["trial"]
    target = role["code"]
    require(trial["source"] == source and trial["target"] == target, "wrong trial")
    require(trial["transition"] == [[source, target]] and trial["grants"] > 0, "no persisted grants")
    native = wstr(name) + struct.pack("<I", 8) + wstr(target) + wstr(source) + bytes(4)
    require(trial["native_class_confirmation"] == "0x2465" and bytes.fromhex(trial["confirmation"]) == native,
            "unbound class-change notice")
    actions = trial["requests"]
    require([x["opcode"] for x in actions[-2:]] == ["0x4b2", "0x138"], "missing trial operations")
    require(actions[-2]["payload_sha256"] == digest(wstr(trial["quest"])), "wrong accepted quest")
    receipts = trial["receipts"]
    require(any(x["bound"] and x["opcode"] == hex(59898) for x in receipts), "missing active quest")
    require(any(x["bound"] and x["opcode"] == hex(5389) for x in receipts), "missing completion snapshot")
    require("refusal" not in trial, "rejected trial")


def panel(role):
    values = {}
    for frame in role["panel_raw"]:
        raw = bytes.fromhex(frame)
        actor, field, array, count = struct.unpack_from("<IHHI", raw)
        require((actor, field, array) == (role["serial"], 18230, 52878), "wrong panel owner")
        require(len(raw) == 12 + 12 * count, "short panel")
        values.update(struct.iter_unpack("<Id", raw[12:]))
    for key in ("MaxMp", "MaxHp", "AttackSpeed", "AttackPower"):
        actual = values[sdbm(key.lower())]
        require(math.isfinite(actual) and actual > 0 and actual == role["panel"][key], "panel changed")
    require(role["panel"]["Mp"] is None, "initial MP needs a separate measured baseline")
    return values[sdbm("maxmp")]


def check_mana(role, catalog):
    from gameplay_e2e import op_hash16
    cls = catalog["classes"][role["number"]]
    maximum = panel(role)
    before, previous = maximum, role["stage_ns"]
    requests = [entry for entry in role["requests"] if entry["opcode"] == "0xa99e"]
    require(len(role["casts"]) == len(requests) == 2, "exactly two skill observations required")
    spent = 0
    for index, (item, request) in enumerate(zip(role["casts"], requests, strict=True)):
        name = item["skill"]
        spec = catalog["skills"][name]
        require(name in cls["candidates"] and 0 < item["level"] <= spec["maximum"], "unknown ability")
        require([name, item["level"], item["source"]] in role["learned"], "unlearned ability")
        expected = struct.pack("<IHHIHf", sdbm(name), op_hash16("Param"), op_hash16("associative_array"), 0, 0, 0.)
        require(expected == bytes.fromhex(item["request"]) and digest(expected) == request["payload_sha256"],
                "skill payload mismatch")
        require(request["sent_ns"] == item["sent_ns"] and previous < item["sent_ns"] < item["ack_ns"],
                "overlapping or unordered skills")
        reply = bytes.fromhex(item["reply"])
        actor, field, array, count, stat, remaining = struct.unpack("<IHHIId", reply)
        require((actor, field, array, count, stat) == (role["serial"], 18230, 52878, 1, sdbm("mp")),
                "ambient report is not a cast")
        cost = math.ceil(spec["mana"] * maximum if spec["mana"] <= 1 else spec["mana"])
        require(remaining == item["after"] == before - cost >= 0 and item["before"] == before,
                "observed MP delta mismatch")
        require(item["baseline"] == ("prior_ack" if index else "max_mp_reference"), "wrong baseline")
        require(cost == item["projected_cost"] and item["projected_after"] == remaining and item["cost_matches"],
                "projected cost mismatch")
        spent += int(cost > 0)
        before, previous = remaining, item["ack_ns"]
    return spent


def check_contact(role, hits):
    sample, later = role["casts"]
    requests = [x for x in role["requests"] if x["opcode"] == "0xa6b8"]
    source = role["serial"]
    owned = [x for x in hits if x["serial"] == source]
    if "contact" not in sample:
        require(role["number"] == 26 and not role["eligible_targets"] and not owned and not requests,
                "unexpected missing contact")
        return None
    target = sample["contact"]
    require(len(owned) == 1 and len(requests) == 1 and "contact" not in later, "unexpected hit count")
    require(target["kind"] == "pop" and target["npc"] != "Tutorial_GuideView", "invalid target")
    headers = [bytes.fromhex(text) for text in role["pop_headers"]]
    [header] = [raw for raw in headers if struct.unpack_from("<II", raw) == (target["slot"], target["actor"])]
    require(len(header) == 36 and struct.unpack_from("<QQ", header, 20) == (target["cap"], target["before"]),
            "spawn health mismatch")
    payload = bytes.fromhex(target["request"])
    require(len(payload) == 117 and struct.unpack_from("<II", payload, 16) == (target["actor"], source)
            and requests[0]["payload_sha256"] == digest(payload), "wrong submitted actors")
    require(sample["ack_ns"] < target["sent_ns"] < target["received_ns"] < later["sent_ns"], "outside cast order")
    victim, hp, update, _, actor, _ = struct.unpack("<IQBBII", bytes.fromhex(target["reply"]))
    require((victim, actor, update) == (target["actor"], source, 1), "different HP subject or sender")
    hit = owned[0]
    require(hit["actor"] == victim and target["after"] == hp < target["before"] and hit["damage"] > 0,
            "zero or unconfirmed hit")
    require(hit["before"] == target["before"] and hit["cap"] == target["cap"]
            and hit["hp"] == hit["after"] and int(hit["after"]) == hp, "server trace disagrees with player")
    return dict(target=target["npc"], before=target["before"], after=hp,
                hp_loss=target["before"] - hp, server_integer_amount=hit["damage"])


def verify_roles(run, catalog, equipment):
    roster = run["roles"]
    require(run["roster_size"] == len(roster) == 32 and run["trials"] == 16, "incomplete roster")
    require(sorted(run["keys"]) == [role["number"] for role in roster] == list(range(1, 33)), "missing class")
    require(len({r["serial"] for r in roster}) == len({r["cid"] for r in roster}) == 32, "identity reuse")
    require(len(run["hits"]) == 31, "unexpected server contact total")
    observed = []
    for role in roster:
        require("failure" not in role and role["phase"] == "verified" and role["all_mp_match"], "role failed")
        check_actor(role, catalog, equipment)
        gear = check_gear(role, equipment)
        debits = check_mana(role, catalog)
        result = check_contact(role, run["hits"])
        elapsed = role["casts"][1]["ack_ns"] - role["casts"][0]["sent_ns"]
        observed.append(dict(number=role["number"], code=role["code"], path=role["path"], stage=role["stage"],
                             level=role["role_level"], panel=role["panel"], starter_row=gear["row"],
                             skills=[item["skill"] for item in role["casts"]],
                             mana=[item["after"] for item in role["casts"]], paid=debits,
                             observation_ns=elapsed, contact=result))
    return observed


def verify_run(run, catalog, equipment):
    require(run.get("verified_log") and run["exit"] == 0 and not run.get("failed"), "failed JVM")
    require(not run["rejections"] and not any(count for key, count in run["alerts"].items() if key != " WARN "),
            "unclean server log")
    rows = verify_roles(run, catalog, equipment)
    paths = Counter(x["path"] for x in rows)
    require(paths == Counter(create=15, trial=16, synthetic_identity=1), "invalid class partitions")
    paid = sum(row["paid"] for row in rows)
    overlap = any(max(a["selection_ns"], b["selection_ns"]) < min(a["stage_ns"], b["stage_ns"])
                  for a, b in zip(run["roles"], run["roles"][1:]))
    if run["workers"] == 2:
        require(overlap, "no concurrent selection window observed")
    return dict(paths=dict(paths), roles=rows, cast_receipts=2 * len(rows), positive_cost=paid,
                zero_cost=2 * len(rows) - paid, same_session_mp_deltas=len(rows),
                first_cast_reference="MaxMp, not measured current Mp", overlapping_selection=overlap,
                hp_decreases=sum(bool(x["contact"]) for x in rows),
                first_wave_missing=[x["number"] for x in rows if not x["contact"]],
                unbound_prior_snapshots=sum(not rec["bound"] and rec["opcode"] == hex(5389)
                    for row in run["roles"] for rec in row.get("trial", {}).get("receipts", ())),
                static_counts=catalog["counts"], gear_source_disagreements=legacy_disagreements(equipment),
                scope="tutorial skill use; no animation, bone contact, complete 60s rotation or DPS claim")


def legacy_disagreements(equipment):
    mismatches = {}
    for cls, source in equipment.items():
        rows = source["legacy"]
        if len(rows) != 1 or rows[0][3] != source["row"] or rows[0][0] != cls:
            mismatches[cls] = source
    return mismatches


def check_evidence(base, work, build, current):
    run = load(work / "combat.json")
    require(file_hash(base / build / "social.jar") == run["jar"], "different JAR")
    require(file_hash(work / "catalog.json") == run["catalog"], "static digest mismatch")
    require(load(work / "catalog.json") == json.loads(json.dumps(current)), "different source catalog")
    require(run["seed"]["source_hash"] == current["seed_sha256"], "unverified source")
    snapshot = work / "script-version"
    scripts = snapshot if snapshot.is_dir() else Path(__file__).resolve().parent
    for key, name in (("script", "journey"), ("source", "catalog"), ("runner", "loopback")):
        require(file_hash(scripts / ("zenith_combat_" + name + ".py")) == run[key], "producer differs")
    [trace] = work.glob("log-*/console.log")
    for key, value in read_log(trace).items():
        require(value == run[key], "log differs: " + key)
    before = load(work / "copy-manifest-before-cleanup.json")
    after = load(work / "copy-cleanup.json")
    require(before and set(after["files"]) == {item["name"] for item in before}, "copy manifest differs")
    require(after["all_gone"] and after["reclaimed_bytes"] == sum(item["size"] for item in before),
            "cleanup receipt differs")
    require("test-only.db" in after["files"] and not any(work.glob("test-only.db*")), "copy not reclaimed")
    return run, after


def corruptions(original):
    def altered(path, value):
        cloned = deepcopy(original)
        here = cloned
        for part in path[:-1]:
            here = here[part]
        here[path[-1]] = value
        return cloned
    first = ["roles", 0]
    yield "duplicate_class", altered(first + ["number"], 2)
    yield "wrong_actor", altered(first + ["serial"], original["roles"][1]["serial"])
    yield "missing_target", altered(first + ["casts", 0, "contact", "actor"], 0)
    yield "ambient_mp", altered(first + ["casts", 0, "reply"], "00" * 24)
    yield "stale_ability", altered(first + ["learned"], [])
    yield "wrong_mp", altered(first + ["casts", 1, "after"], -1)
    yield "wrong_initial_basis", altered(first + ["casts", 0, "baseline"], "prior_ack")
    yield "unbound_quest", altered(["roles", 2, "trial", "receipts"], [])
    yield "unconfirmed_trial", altered(["roles", 2, "trial", "confirmation"], "")
    yield "pretend_promotion", altered(["roles", 14, "path"], "trial")
    yield "bad_starting_item", altered(["roles", 1, "created_main", 0, "row"], 0)
    yield "wrong_equipped", altered(["roles", 1, "selected_gear", 0, "row"], 0)
    yield "late_server_reset", altered(["alerts", "Connection reset"], 1)
    yield "missing_hurt", altered(["hits"], original["hits"][:-1])
    yield "wrong_server_amount", altered(["hits", 0, "damage"], 0)
    yield "same_ack_reused", altered(first + ["casts", 1, "reply"], original["roles"][0]["casts"][0]["reply"])
    yield "fake_second_timestamp", altered(first + ["casts", 1, "sent_ns"], 1)
    yield "cross_role_hp", altered(first + ["casts", 0, "contact", "reply"],
                                   original["roles"][1]["casts"][0]["contact"]["reply"])


def main():
    parser = argparse.ArgumentParser(description="Replay evidence, without opening live character data.")
    parser.add_argument("build")
    parser.add_argument("tag")
    args = parser.parse_args()
    require(re.fullmatch(r"combat-build-\d{2}", args.build) and re.fullmatch(r"combat-all\d{2}", args.tag),
            "unrecognized run")
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    base = root / "runs/social"
    work = base / args.tag
    require(work.resolve(strict=True) == work and root / "server/tools" == Path(__file__).resolve().parent,
            "foreign run")
    sys.path.insert(0, str(root / "server/server-source/tools"))
    catalog = static_catalog(root)
    gear = source_rows(root, catalog)
    run, cleanup = check_evidence(base, work, args.build, catalog)
    report = verify_run(run, catalog, gear)
    report.update(pid=run["pid"], jar=run["jar"], catalog_sha256=run["catalog"],
                  evidence_sha256=file_hash(work / "combat.json"), cleanup=cleanup, alerts=run["alerts"])
    rejected = []
    for reason, amended in corruptions(run):
        try:
            verify_run(amended, catalog, gear)
        except ValueError:
            rejected.append(reason)
        else:
            raise ValueError("accepted inconsistent evidence: " + reason)
    report["negative_controls"] = rejected
    print(json.dumps(report, indent=2, ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    main()
