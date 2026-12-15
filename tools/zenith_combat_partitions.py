# 【模块职责】严格区分同一对象归属、无归属的普通 HP 变化和仅施法；核原始启动标记的先后次序。
# 【上游入口与下游输出】只读已结束的本机计时试验与静态白名单；输出与严格全归因判决分开的分组诊断。
# 【线程模型与不变量】单进程；消费所有事件且一对一配对，普通击中不能作为技能抵扣。
# 【安全修改指南（供人类与轻量 AI 阅读）】不改原始回执、生产计时或伤害。不将超过静态时点解释为命中判定。
import argparse
from collections import Counter, defaultdict
from copy import deepcopy
import json
import math
import os
from pathlib import Path
import re
import sys

from zenith_combat_catalog import file_hash, require, static_catalog
from zenith_combat_contact_verify import audit_contact, journal, read_events, source_window
from zenith_combat_cues import after_ack, cue_table
from zenith_combat_minute_verify import target_flags, validate, verify_entities
from zenith_combat_verify import check_evidence, load, source_rows


def ordinary(window, receipt, log, available):
    require(receipt["write_ns"] <= receipt["sent_ns"] < receipt["received_ns"], "ordinary input order")
    matches = [key for key, event in available.items()
               if receipt["write_ns"] <= event["now"] <= receipt["received_ns"]]
    require(len(matches) == 1, "unmatched or ambiguous ordinary HP")
    sample = available.pop(matches[0])
    amount = sample["amount"]
    require(math.isfinite(amount) and amount > 0 and int(amount) == log["damage"], "bad ordinary amount")
    require(max(0.0, log["before"] - amount) == sample["after"] == log["after"], "bad ordinary remainder")
    return dict(amount=amount, loss=log["before"] - sample["after"], elapsed_ns=sample["now"] - window["now"],
                relative_to_expiry_ns=sample["now"] - window["until"])


def classify(mark, speed, cast, sample, timed):
    if "contact" not in cast:
        require("delay_from_ack_ns" not in cast, "delay on air cast")
        return "no_contact"
    delay = after_ack(mark, speed)
    if not timed or delay is None:
        require("delay_from_ack_ns" not in cast, "invented marker")
    else:
        require(cast.get("delay_from_ack_ns") == delay, "marker not applied")
        require(cast["contact"]["write_ns"] >= cast["ack_ns"] + delay, "early client contact")
        require(sample["elapsed_ns"] >= delay, "early server contact")
    if delay is None:
        return "unresolved_marker"
    return "before_marker" if sample["elapsed_ns"] < delay else "at_or_after_marker"


def observed_cast(values, request, role, key, rule):
    window = values["windows"][key]
    name = request["skill"]
    row = dict(skill=name, level=window["level"], source=request["source"], cost=window["cost"],
               script_not_verified=rule, mapped=window["mapped"], window_ns=window["until"] - window["now"])
    receipt = request.get("contact")
    event = values["skills"].get(key)
    if receipt is None:
        require(event is None, "unexpected contact")
        row.update(kind="air")
    else:
        log = next(values["owner_hits"], None)
        require(log is not None, "missing log")
        if event is not None:
            row["applied"] = audit_contact(window, event, receipt, log)
            row.update(kind="skill")
        else:
            row["ordinary"] = ordinary(window, receipt, log, values["basic"])
            row.update(kind="ordinary")
    marker = values["table"][str(role["number"])][name]
    outcome = row.get("applied", row.get("ordinary"))
    cue = classify(marker, role["panel"].get("AttackSpeed"), request, outcome, values["timed"])
    row.update(timing=cue, definition=marker["status"])
    if "delay_ns" in marker:
        row.update(marker_ns=marker["delay_ns"], sequence=marker["sequence"])
    return row


def bind(run, catalog, flags, table, journal_data):
    windows, contacts, basic = journal_data
    values = dict(windows=windows, skills=contacts, basic=dict(enumerate(basic)), table=table,
                  timed="cue_table" in run)
    by_actor = defaultdict(list)
    for row in run["hits"]:
        by_actor[row["serial"]].append(row)
    roles = []
    consumed = set()
    for role in run["roles"]:
        values["owner_hits"] = iter(by_actor.pop(role["serial"], ()))
        samples = []
        for cast in role["casts"]:
            name = cast["skill"]
            index = source_window(cast, catalog["skills"][name], windows)
            require(index not in consumed, "reused window")
            consumed.add(index)
            condition = flags[name]
            rule = None
            if condition["SkillActivateCondition/Enable"] == "true":
                rule = condition["SkillActivateCondition/ScriptFuncName"]
                require(rule, "missing script identity")
            samples.append(observed_cast(values, cast, role, index, rule))
        require(next(values["owner_hits"], None) is None, "unclaimed HP record")
        roles.append(dict(number=role["number"], code=role["code"], path=role["path"], samples=samples))
    require(consumed == set(windows) and set(contacts) <= consumed, "orphan application")
    require(not values["basic"] and not by_actor, "unused ordinary or owner")
    return roles


def stats(items):
    linked = [x["applied"] for x in items if x["kind"] == "skill"]
    plain = [x["ordinary"] for x in items if x["kind"] == "ordinary"]
    return dict(casts=len(items), mp=math.fsum(x["cost"] for x in items), paired=len(linked),
                skill_loss=math.fsum(x["loss"] for x in linked), raw_skill=math.fsum(x["amount"] for x in linked),
                ordinary=len(plain), ordinary_loss=math.fsum(x["loss"] for x in plain),
                raw_ordinary=math.fsum(x["amount"] for x in plain), air=len(items) - len(linked) - len(plain),
                unresolved_script=sum(bool(x["script_not_verified"]) for x in items))


def summary(roles, original):
    items = []
    for row in roles:
        items.extend(row["samples"])
    totals = stats(items)
    require((totals["casts"], totals["mp"], totals["paired"] + totals["ordinary"],
             totals["skill_loss"] + totals["ordinary_loss"], totals["air"])
            == (original["confirmed"], original["debits"], original["hp_receipts"],
                original["actual_hp_loss"], original["air_casts"]), "wire totals")
    require(totals["raw_skill"] + totals["raw_ordinary"] == original["server_amount_including_overkill"],
            "raw server totals")
    markers = [x for x in items if "marker_ns" in x and x["kind"] == "skill"]
    by_time = Counter(x["timing"] for x in items if x["kind"] == "skill")
    grouped = defaultdict(list)
    for item in markers:
        grouped[item["skill"]].append(item)
    fields = {}
    for name, selected in grouped.items():
        fields[name] = dict(rows=len(selected), reached=sum(x["timing"] == "at_or_after_marker" for x in selected),
                            rates=Counter(x["sequence"] for x in selected),
                            min_elapsed_ns=min(x["applied"]["elapsed_ns"] for x in selected),
                            max_elapsed_ns=max(x["applied"]["elapsed_ns"] for x in selected))
    return dict(totals=totals, attributed_timing=by_time, direct_skills=fields,
                paired_marker_sources=Counter(x["sequence"] for x in markers))

def bad_inputs(run, data):
    windows, contacts, basic = data
    first = next(iter(contacts))
    for label, field, replacement in (
            ("wrong_first_segment", "segment", 1), ("missing_rate", "rate", -1),
            ("wrong_amount", "amount", -1), ("changed_hp", "after", -1),
            ("unrelated_time", "now", windows[first]["until"])):
        copy = deepcopy(contacts)
        copy[first][field] = replacement
        yield label, run, (windows, copy, basic)
    short = contacts.copy()
    short.pop(first)
    yield "missing_application", run, (windows, short, basic)
    duplicate = windows.copy()
    duplicate[-1] = windows[first]
    yield "ambiguous_window", run, (duplicate, contacts, basic)
    yield "unclaimed_ordinary", run, (windows, contacts, basic + [dict(now=0, amount=1, after=0)])
    if basic:
        yield "missing_ordinary", run, (windows, contacts, basic[1:])
        yield "duplicate_ordinary", run, (windows, contacts, basic + basic[:1])
        for field, replacement in (("now", -1), ("amount", -1), ("after", -1)):
            changed = deepcopy(basic)
            changed[0][field] = replacement
            yield "bad_ordinary_" + field, run, (windows, contacts, changed)
    if "cue_table" in run and any("delay_from_ack_ns" in cast for role in run["roles"] for cast in role["casts"]):
        for field in ("missing_marker", "early_contact"):
            altered = deepcopy(run)
            chosen = next(x for r in altered["roles"] for x in r["casts"] if "delay_from_ack_ns" in x)
            if field == "missing_marker":
                chosen.pop("delay_from_ack_ns")
            else:
                chosen["contact"]["write_ns"] = chosen["ack_ns"] + chosen["delay_from_ack_ns"] - 1
            yield field, altered, data


def controls(run, catalog, flags, markers, data):
    rejected = []
    for label, attempt, sample in bad_inputs(run, data):
        try:
            bind(attempt, catalog, flags, markers, sample)
        except ValueError:
            rejected.append(label)
        else:
            raise ValueError("admitted corruption: " + label)
    return rejected


def check_marker(root, directory, run, catalog):
    table = cue_table(root, catalog)
    if "cue_table" in run:
        origin = directory / "script-version/zenith_combat_cues.py"
        require(file_hash(origin) == run["cue_module"] == file_hash(Path(__file__).with_name(origin.name)),
                "source timing module changed")
        saved = directory / "cues.json"
        require(file_hash(saved) == run["cue_table"] and load(saved) == table, "cue table changed")
    return table


def inspect(root, directory, build):
    catalog = static_catalog(root)
    run, cleanup = check_evidence(directory.parent, directory, build, catalog)
    flags = target_flags(root)
    report = validate(run, catalog, source_rows(root, catalog), flags)
    original = load(directory / "verified.json")
    require(all(original[k] == v for k, v in json.loads(json.dumps(report, allow_nan=False)).items()),
            "minute review mismatch")
    require(original["evidence_sha256"] == file_hash(directory / "combat.json")
            and original["cleanup"] == cleanup and original["jar"] == run["jar"]
            and original["pid"] == run["pid"], "unrelated minute review")
    require(original["npc_classification"] == json.loads(json.dumps(verify_entities(root, run))),
            "npc review changed")
    table = check_marker(root, directory, run, catalog)
    source = directory / "practice-contacts.tsv"
    require(run["contact_trace"] and run["journal"] == file_hash(source), "missing journal binding")
    data = read_events(source)
    verdict = "no ordinary entry"
    if data[2]:
        try:
            journal(source)
        except ValueError as failure:
            require(str(failure) == "ordinary hit cannot be attributed to the selected skill", "strict verdict")
            verdict = str(failure)
        else:
            raise ValueError("ordinary contact accepted by strict reader")
    roles = bind(run, catalog, flags, table, data)
    result = summary(roles, report["totals"])
    result.update(pid=run["pid"], jar=run["jar"], minute_sha256=file_hash(directory / "verified.json"),
                  observed_sha256=run["journal"], cue_timing="cue_table" in run,
                  strict_reader=verdict, verifier_sha256=file_hash(Path(__file__)),
                  negative_checks=controls(run, catalog, flags, table, data), roles=roles,
                  notes=["This partition does not override the original all-skill attribution verdict.",
                         "Source marker reached is not animation, projectile identity or collision proof.",
                         "A matching row is not proof of effect conditions or rate accuracy."])
    return result


def main():
    parser = argparse.ArgumentParser(description="Partition completed local minute observations only.")
    parser.add_argument("build")
    parser.add_argument("tag")
    args = parser.parse_args()
    require(re.fullmatch(r"combat-build-\d{2}", args.build) and re.fullmatch(r"combat-minute\d{2}", args.tag),
            "unknown test path")
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    directory = root / "runs/social" / args.tag
    require(directory.resolve(strict=True) == directory
            and Path(__file__).resolve().parent == root / "server/tools",
            "untrusted local test path")
    sys.path.insert(0, str(root / "server/server-source/tools"))
    print(json.dumps(inspect(root, directory, args.build), indent=2, ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    main()
