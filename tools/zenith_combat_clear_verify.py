# 【模块职责】在回归后离线逐条核对 0x1DD9 当前蓝、面板上限、扣蓝、回村、合法换区和选角。
# 【上游入口与下游输出】仅消费 zenith_combat_clear 新建的本地证据、已登记原始静态库和测试日志。
# 【线程模型与不变量】单线程顺序复核，不访问线上连接；角色 ID、场景对象号、原生许可 OID 分别核实。
# 【安全修改指南（供人类与轻量 AI 阅读）】重登按新连接测量，不当作持久化；无损失的空施法不算伤害。

import argparse
from copy import deepcopy
import json
import os
from pathlib import Path
import re
import struct
import sys

from zenith_combat_catalog import file_hash, require, sdbm, static_catalog
from zenith_combat_clear import PRACTICE, TARGET
from zenith_combat_loopback import read_log
from zenith_combat_minute_verify import (check_minute, initial_actor, observe_hp, observe_mana, positive_panel,
                                         target_flags, verify_cast, verify_entities, verify_progression,
                                         verify_targeting, verify_window, zero_or_conditional)
from zenith_combat_verify import digest, load, source_rows


def load_evidence(base, work, build, catalog):
    raw = load(work / "clear.json")
    require(raw["exit"] == 0 and not raw["rejections"], "server refusal or missing exit")
    require(not any(n for k, n in raw["alerts"].items() if k != " WARN "), "server event")
    require(file_hash(base / build / "social.jar") == raw["jar"], "changed build")
    require(raw["catalog"] == file_hash(work / "catalog.json")
            and json.loads(json.dumps(catalog)) == load(work / "catalog.json"), "changed catalog")
    require(raw["seed"]["source_hash"] == catalog["seed_sha256"], "wrong source")
    snapshot = work / "script-version"
    files = snapshot if snapshot.is_dir() else Path(__file__).resolve().parent
    expected = {"clear", "observe", "catalog", "journey", "loopback"}
    if raw["reselect"]:
        expected.add("switch")
    require(set(raw["modules"]) == expected, "missing producer identity")
    for name in expected:
        require(file_hash(files / ("zenith_combat_" + name + ".py")) == raw["modules"][name],
                "different producer")
    [trace] = work.glob("log-*/console.log")
    for key, value in read_log(trace).items():
        require(value == raw[key], "changed log " + key)
    before = load(work / "copy-manifest-before-cleanup.json")
    after = load(work / "copy-cleanup.json")
    require(before and set(after["files"]) == {item["name"] for item in before}, "copy manifest differs")
    require(after["all_gone"] and after["reclaimed_bytes"] == sum(item["size"] for item in before)
            and not any(work.glob("test-only.db*")), "copy cleanup missing")
    return raw, after


def verify_license(row, stage):
    from gameplay_e2e import op_hash16, wstr
    live = row["town"]
    [entry] = [r for r in live["licenses"] if r[:2] == [stage, "NORMAL"]]
    _, _, oid, mode, source = entry
    [wire] = [r for r in row["licenses"][-1]["filtered"] if r["stage"] == stage]
    packed = (wstr(stage) + struct.pack("<HH", op_hash16("item_second_" + str(wire["index"])), 63039)
              + wstr("NORMAL") + struct.pack("<QI", oid, mode))
    require(wire["raw"] == packed.hex() and wire["oid"] == oid > 0, "different wire license")
    require(row["licenses"][-1]["at_ns"] <= live["at_ns"], "license obtained after entry")
    if stage == PRACTICE or row["number"] == 1:
        require(source == "LEVEL:3" and live["level"] >= 3, "not a level-three license")
    else:
        require(source == "DEFAULT:GeneralInfo_CN.xml", "non-native entitlement")
    return dict(stage=stage, oid=oid, source=source)


def check_town(row):
    before, after, town = row["before"], row["after"], row["town"]
    first = row["tutorial"]
    require(before["number"] == after["number"] == town["number"] == row["number"], "different character")
    require(before["level"] == 1 and after["level"] == town["level"] == 3, "unexpected level transition")
    require(not any(x[0] == PRACTICE for x in before["licenses"]), "practice pre-granted")
    require(not before["cleared"] and after["cleared"] == town["cleared"]
            and town["cleared"][0][:2] == [first["stage"], "NORMAL"], "no natural clear")
    commands = row["return_requests"]
    require([x["opcode"] for x in commands] == ["0x943f", "0xfe97", "0x8d5c"], "unexpected return commands")
    ret = row["return_ack"]
    require(ret["town"] == "Ep01Village01" and row["settlement"][0]["at_ns"] < commands[0]["sent_ns"]
            < ret["at_ns"] < commands[1]["sent_ns"] < town["at_ns"], "unbound village return")
    require(all(x["opcode"] != hex(6941) for x in first["requests"]), "not a no-claim journey")
    return dict(initial_level=before["level"], level_after_settlement=after["level"], town=ret["town"],
                normal=verify_license(row, TARGET[row["number"]]), practice_license=verify_license(row, PRACTICE))


def scene_step(segment, serial, age, owned, catalog, flags):
    from gameplay_e2e import wstr
    from local_qa import fixture_name
    number = segment["number"]
    actor = segment["actors"][-1]
    require(segment["serial"] == actor["serial"] == serial, "wrong selected actor")
    require(segment["cid"] == owned[number] and segment["phase"] == "measured", "wrong character")
    [selection] = segment["select"]
    expected = fixture_name(9201 if number == 1 else 9302)
    require([x["opcode"] for x in selection] == ["0x8caf", "0x67ee"]
            and selection[0]["payload_sha256"] == digest(wstr(expected)), "mismatched selection")
    stage = segment["starts"][-1]
    require(stage["stage_hash"] == sdbm(segment["stage"]) and stage["difficulty"] == 1
            and selection[-1]["sent_ns"] < stage["at_ns"] <= actor["at_ns"], "stage mismatch")
    if "deselect" in segment:
        reset = segment["deselect"]
        require(reset["request"]["opcode"] == hex(53506) and reset["request"]["payload_sha256"] == digest(b"")
                and reset["reply"] == "00000000" and reset["at_ns"] < selection[0]["sent_ns"], "bad deselect")
    [cast] = segment["casts"]
    [command] = [c for c in segment["requests"] if c["opcode"] == "0xa99e"]
    maximum = segment["maximum"]
    role = dict(segment, actor=actor, panel={"MaxMp": maximum}, role_level=age, begin_ns=actor["at_ns"],
                end_ns=cast["ack_ns"])
    mana = initial_actor(role)
    require(cast["before"] == mana and cast["baseline"] == "actor_0x1dd9", "wrong first balance")
    normalized = dict(cast, maximum=maximum, target_requested=False)
    cost = verify_cast(role, normalized, command, catalog, flags, {})
    require(cast["after"] == segment["cast_after"] == mana - cost, "wrong MP change")
    return dict(number=number, serial=serial, current=mana, maximum=maximum, skill=cast["skill"],
                cost=cost, after=cast["after"], level=age, stage=segment["stage"])


def selection_chain(row, catalog, flags):
    owned = {1: row["tutorial"]["cid"], 2: row["sibling_create"]["cid"]}
    first = row["tutorial"]
    require(len(set(owned.values())) == 2 and row["sibling_create"]["same_synthetic_account"],
            "not independent same-account roles")
    labels = ("reselected", "original_again", "sibling_again", "relogin")
    steps = []
    for key, number in zip(labels, (2, 1, 2, 2), strict=True):
        segment = row[key]
        require(segment["number"] == number and ("deselect" in segment) == (key != "relogin"),
                "wrong selection sequence")
        steps.append(scene_step(segment, segment["serial"], 3 if number == 1 else 1, owned, catalog, flags))
    b, a, b2, login = steps
    require(b["current"] == b["maximum"] == login["current"] == login["maximum"], "new owner not fresh")
    require(a["current"] == first["casts"][-1]["after"] < a["maximum"], "first role crossed over")
    require(b2["current"] == b["after"] < b2["maximum"], "second role balance not retained")
    require(b2["after"] < b["after"] == login["after"], "relogin initially reused the wrong state")
    return steps


def next_stage(row, catalog, flags, hits):
    current, previous = row["next"], row["tutorial"]
    require(current["stage"] == TARGET[row["number"]] and current["serial"] == previous["serial"],
            "wrong follow-on stage or actor")
    require(current["phase"] == "observed" and current["all_mp_match"] and not current["unconfirmed"],
            "unconfirmed next-stage action")
    span = current["end_ns"] - current["begin_ns"]
    require(span >= 60_000_000_000, "short next-stage window")
    start = row["starts"][-1]
    require(start["stage_hash"] == sdbm(current["stage"]) and start["difficulty"] == 1
            and row["town"]["at_ns"] < start["at_ns"] < current["actor"]["at_ns"], "wrong stage reply")
    previous_mp = previous["casts"][-1]["after"]
    require(current["actor"]["mp"] == previous_mp and int(previous_mp) == previous_mp,
            "current MP did not survive a map change")
    for actor in row["actors"]:
        prior = [c for c in previous["casts"] if c["ack_ns"] <= actor["at_ns"]]
        if prior and actor["at_ns"] <= current["begin_ns"]:
            require(actor["mp"] == min(actor["cap"], prior[-1]["after"]), "cross-sector MP changed")
    positive_panel(current)
    verify_targeting(current)
    travel = verify_progression(current)
    timing = verify_window(current)
    commands = [x for x in current["requests"] if x["opcode"] == "0xa99e"]
    require(commands and len(commands) == len(current["casts"]), "incorrect inputs")
    mana = observe_mana(current, commands, catalog, flags)
    hp = observe_hp(current, hits)
    return dict(number=row["number"], stage=current["stage"], duration_ns=span,
                tutorial_final_mp=previous_mp, next_start_mp=current["actor"]["mp"],
                next_cap=current["actor"]["cap"], **mana, **hp, **timing, **travel,
                **zero_or_conditional(current, catalog, flags))


def verify(run, catalog, gear, flags):
    roster = [1] if run["reselect"] else sorted(TARGET)
    rows = run["roles"]
    require([r["number"] for r in rows] == roster and not any(r.get("failure") for r in rows),
            "invalid or incomplete roster")
    required = {r["tutorial"]["serial"] for r in rows}
    require(len(required) == len(roster) and {h["serial"] for h in run["hits"]} == required, "missing trace")
    reports = []
    for r in rows:
        first = r["tutorial"]
        owned = [x for x in run["hits"] if x["serial"] == first["serial"]]
        count = sum("contact" in c for c in first["casts"])
        initial = check_minute(first, catalog, gear, flags, owned[:count])
        report = dict(tutorial=initial, route=check_town(r))
        require(initial["settled"] and initial["first_source"] == "actor_0x1dd9", "not an earned opening")
        if run["reselect"]:
            require(count == len(owned), "unexpected damage after selection")
            report["selection_chain"] = selection_chain(r, catalog, flags)
        else:
            report["next"] = next_stage(r, catalog, flags, owned[count:])
        reports.append(report)
    return reports


def controls(run, catalog, gear, flags):
    cases = [(("town", "level"), 2), (("before", "level"), 3),
             (("return_ack", "town"), "unknown"), (("after", "cleared"), []),
             (("tutorial", "actor", "mp"), -1), (("tutorial", "serial"), -1)]
    if run["reselect"]:
        cases.extend([(("reselected", "cid"), -1), (("sibling_again", "serial"), -1),
                      (("original_again", "actors", -1, "mp"), 190),
                      (("relogin", "casts", 0, "after"), 0),
                      (("reselected", "deselect", "reply"), "01000000")])
    else:
        cases.extend([(("next", "actor", "mp"), 190), (("next", "stage"), PRACTICE),
                      (("next", "serial"), -1), (("next", "end_ns"), 0)])
    rejected = []
    for path, value in cases:
        changed = deepcopy(run)
        current = changed["roles"][0]
        for key in path[:-1]:
            current = current[key]
        current[path[-1]] = value
        try:
            verify(changed, catalog, gear, flags)
        except ValueError:
            rejected.append(".".join(map(str, path)))
        else:
            raise ValueError("accepted inconsistent evidence " + str(path))
    return rejected


def fixed_controls(root, scenes):
    rejected = []
    for role in scenes:
        for event in role["spawns"]:
            if event["kind"] != "wave" or event["cap"] != 0 or event["born"] != 0:
                continue
            for key, value in (("hostile", True), ("sector", "invalid-sector"), ("npc", "nonexistent-actor")):
                changed = dict(event)
                changed[key] = value
                test = dict(roles=[dict(stage=role["stage"], spawns=[changed])])
                try:
                    verify_entities(root, test)
                except ValueError:
                    rejected.append("fixed_actor." + key)
                else:
                    raise ValueError("admitted changed fixed actor: " + key)
    return rejected


def main():
    parser = argparse.ArgumentParser(description="Verify local synthetic selection and stage evidence.")
    parser.add_argument("build")
    parser.add_argument("tag")
    args = parser.parse_args()
    require(re.fullmatch(r"combat-build-\d{2}", args.build) and re.fullmatch(r"combat-clear\d{2}", args.tag),
            "invalid run name")
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    base = root / "runs/social"
    work = base / args.tag
    require(work.resolve(strict=True) == work and root / "server/tools" == Path(__file__).resolve().parent,
            "foreign run")
    sys.path.insert(0, str(root / "server/server-source/tools"))
    catalog = static_catalog(root)
    gear = source_rows(root, catalog)
    flags = target_flags(root)
    raw, cleanup = load_evidence(base, work, args.build, catalog)
    scenes = []
    for row in raw["roles"]:
        scenes.append(row["tutorial"])
        if "next" in row:
            scenes.append(row["next"])
    targets = verify_entities(root, dict(roles=scenes))
    results = verify(raw, catalog, gear, flags)
    rejected = controls(raw, catalog, gear, flags)
    rejected.extend(fixed_controls(root, scenes))
    report = dict(jar=raw["jar"], pid=raw["pid"], evidence_sha256=file_hash(work / "clear.json"),
                  cleanup=cleanup, negative_controls=rejected, alerts=raw["alerts"], targets=targets,
                  roles=results, scope="same connection only, no stored resource or practice room claim")
    print(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
