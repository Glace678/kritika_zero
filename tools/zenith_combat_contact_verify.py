# 【模块职责】把正式施法回执、同对象片段观察与实际 HP 读数逐项绑定，拒绝纯时间邻近的归因。
# 【上游入口与下游输出】仅回读已结束的本机 60 秒 QA 及静态规则；输出数值、技能来源和证据边界。
# 【线程模型与不变量】单线程；每个请求须唯一匹配，JVM 采样时刻须落在本机请求与回执之间。
# 【安全修改指南（供人类与轻量 AI 阅读）】不记录账号、角色或目标标识。普攻、未命中和未证明脚本条件不得滥算。

import argparse
from collections import defaultdict
from copy import deepcopy
import json
import math
import os
from pathlib import Path
import re
import sys

from zenith_combat_catalog import file_hash, require, static_catalog
from zenith_combat_minute_verify import target_flags, validate, verify_entities
from zenith_combat_verify import check_evidence, load, source_rows


SECOND = 1_000_000_000


def read_events(path):
    rows = path.read_text(encoding="ascii").splitlines()
    size = len(rows) - 2
    require(0 < size <= 2048 and rows[0] == "local-contacts-v1\t" + str(size)
            and rows[-1] == "complete\t" + str(size), "incomplete contact table")
    windows = {}
    damage = {}
    basic = []
    for line, value in enumerate(rows[1:-1]):
        fields = value.split("\t")
        if fields[0] == "C":
            require(10 <= len(fields) <= 265 and fields[8] in ("true", "false"), "invalid window")
            windows[line] = dict(now=int(fields[1]), until=int(fields[2]), cooldown=int(fields[3]),
                                 level=int(fields[4]), before=float(fields[5]), cost=float(fields[6]),
                                 after=float(fields[7]), mapped=fields[8] == "true",
                                 rates=tuple(map(float, fields[9:])))
        elif fields[0] == "H":
            require(len(fields) == 7, "invalid damage sample")
            source = int(fields[2])
            require(source in windows and source not in damage, "orphan or repeated test contact")
            damage[source] = dict(now=int(fields[1]), segment=int(fields[3]), rate=float(fields[4]),
                                  amount=float(fields[5]), after=float(fields[6]))
        else:
            require(fields[0] == "B" and len(fields) == 4, "unknown observation")
            basic.append(dict(now=int(fields[1]), amount=float(fields[2]), after=float(fields[3])))
    return windows, damage, basic


def journal(path):
    windows, damage, basic = read_events(path)
    require(not basic, "ordinary hit cannot be attributed to the selected skill")
    return windows, damage


def expected(cast, definition):
    level = cast["level"]
    scaled = (definition["rate"] + (level - 1) * definition["growth"]) / 100
    count = definition["hits"]
    mapped = definition["exact_segments"]
    factors = definition["projectile_rates"] if mapped else [100] * count
    rates = tuple(scaled * (float(x) / 100) for x in factors)
    require(len(rates) == count and all(math.isfinite(x) and x > 0 for x in rates), "invalid segment")
    return dict(level=level, before=cast["before"], cost=cast["projected_cost"], after=cast["after"],
                mapped=mapped, rates=rates, cooldown=math.ceil(definition["cooldown"] * SECOND),
                duration=int(min(max(count * .3 + .5, .8), 6) * SECOND))


def source_window(cast, definition, windows):
    wanted = expected(cast, definition)
    duration = wanted.pop("duration")
    start, sent, deadline = cast["write_ns"], cast["sent_ns"], cast["ack_ns"]
    require(start <= sent <= deadline, "invalid send bounds")
    possibilities = []
    for line, entry in windows.items():
        if not start <= entry["now"] <= deadline:
            continue
        if entry["until"] - entry["now"] != duration:
            continue
        if all(entry[k] == v for k, v in wanted.items()):
            possibilities.append(line)
    require(len(possibilities) == 1, "missing or ambiguous current cast")
    return possibilities[0]


def audit_contact(window, effect, hit, server):
    require(window["now"] <= effect["now"] < window["until"], "expired segment")
    require(hit["write_ns"] <= hit["sent_ns"] <= hit["received_ns"], "invalid contact bounds")
    require(hit["write_ns"] <= effect["now"] <= hit["received_ns"], "unrelated hit")
    require(effect["segment"] == 0 and effect["rate"] == window["rates"][0], "wrong contact multiplier")
    amount = effect["amount"]
    require(math.isfinite(amount) and amount > 0 and int(amount) == server["damage"], "bad raw damage")
    require(max(0.0, server["before"] - amount) == effect["after"] == server["after"], "wrong HP debit")
    return dict(segment=effect["segment"], multiplier=effect["rate"], amount=amount,
                before=server["before"], after=effect["after"], loss=server["before"] - effect["after"],
                elapsed_ns=effect["now"] - window["now"])


def pair_role(role, catalog, flags, data, owner_log, consumed):
    windows, damage = data
    samples = []
    tracked = 0
    for cast in role["casts"]:
        key = cast["skill"]
        index = source_window(cast, catalog["skills"][key], windows)
        require(index not in consumed, "same cast assigned twice")
        consumed.add(index)
        window = windows[index]
        condition = flags[key]
        rule = None
        if condition["SkillActivateCondition/Enable"] == "true":
            rule = condition["SkillActivateCondition/ScriptFuncName"]
            require(rule, "unnamed activation")
        row = dict(skill=key, source=cast["source"], level=cast["level"], cost=window["cost"],
                   mp_before=window["before"], mp_after=window["after"], segments=len(window["rates"]),
                   exact_rate_sequence=window["mapped"], script_not_verified=rule)
        if "contact" not in cast:
            require(index not in damage, "damage without a requested contact")
        else:
            require(index in damage and tracked < len(owner_log), "missing skill-linked HP")
            row["applied"] = audit_contact(window, damage[index], cast["contact"], owner_log[tracked])
            tracked += 1
        samples.append(row)
    require(tracked == len(owner_log), "unused HP traces")
    return dict(number=role["number"], code=role["code"], path=role["path"], samples=samples)


def bind(run, catalog, flags, data):
    by_actor = defaultdict(list)
    for row in run["hits"]:
        by_actor[row["serial"]].append(row)
    consumed = set()
    result = [pair_role(role, catalog, flags, data, by_actor[role["serial"]], consumed)
              for role in run["roles"]]
    require(consumed == set(data[0]), "extra server-side cast")
    return result


def totals(items):
    records = [item["applied"] for item in items if "applied" in item]
    return dict(casts=len(items), charge=sum(x["cost"] for x in items),
                free=sum(x["cost"] == 0 for x in items), paired=len(records), air=len(items) - len(records),
                mapped=sum("applied" in x and x["exact_rate_sequence"] for x in items),
                raw_damage=math.fsum(x["amount"] for x in records),
                hp_loss=math.fsum(x["loss"] for x in records),
                under_script_condition=sum(bool(x["script_not_verified"]) for x in items))


def rejection_cases(data):
    windows, contacts = data
    first = next(iter(contacts))
    for field, item in (
            ("debit", {"cost": -1}), ("first_balance", {"before": -1}), ("level", {"level": 0}),
            ("cooldown", {"cooldown": -1}), ("expired", {"until": windows[first]["now"]}),
            ("multiplier_source", {"mapped": not windows[first]["mapped"]}), ("rates", {"rates": (0,)})):
        altered = deepcopy(windows)
        altered[first].update(item)
        yield field, (altered, contacts)
    for field, item in (
            ("stage", {"segment": 1}), ("rate", {"rate": 0}), ("damage", {"amount": -1}),
            ("after", {"after": -1}), ("wrong_time", {"now": windows[first]["until"]})):
        altered = deepcopy(contacts)
        altered[first].update(item)
        yield field, (windows, altered)
    missing = deepcopy(contacts)
    missing.pop(first)
    yield "missing_effect", (windows, missing)
    extra = deepcopy(windows)
    extra[-1] = extra[first].copy()
    yield "ambiguous_cast", (extra, contacts)


def negative(run, catalog, flags, data):
    errors = []
    for label, altered in rejection_cases(data):
        try:
            bind(run, catalog, flags, altered)
        except ValueError:
            errors.append(label)
        else:
            raise ValueError("corruption admitted: " + label)
    return errors


def verify(root, work, build):
    catalog = static_catalog(root)
    gear = source_rows(root, catalog)
    flags = target_flags(root)
    run, cleanup = check_evidence(work.parent, work, build, catalog)
    require(run["contact_trace"] and run["journal"] == file_hash(work / "practice-contacts.tsv"),
            "journal changed")
    verify_entities(root, run)
    result = validate(run, catalog, gear, flags)
    original = load(work / "verified.json")
    normalized = json.loads(json.dumps(result, allow_nan=False))
    require(all(original[k] == v for k, v in normalized.items()), "different minute verification")
    require(original["evidence_sha256"] == file_hash(work / "combat.json") and original["cleanup"] == cleanup,
            "wrong evidence file")
    require(original["pid"] == run["pid"] and original["jar"] == run["jar"], "wrong process")
    data = journal(work / "practice-contacts.tsv")
    bound = bind(run, catalog, flags, data)
    attempts = []
    for group in bound:
        attempts.extend(group["samples"])
    counts = totals(attempts)
    source = result["totals"]
    require((counts["casts"], counts["charge"], counts["paired"], counts["hp_loss"])
            == (source["confirmed"], source["debits"], source["hp_receipts"], source["actual_hp_loss"]),
            "MP / HP totals differ")
    under = [x for x in attempts if x["script_not_verified"]]
    grouped = {k:totals([x for x in under if x["skill"] == k]) for k in sorted({x["skill"] for x in under})}
    return dict(pid=run["pid"], jar=run["jar"], minute_sha256=file_hash(work / "verified.json"),
                observed_sha256=run["journal"], verifier_sha256=file_hash(Path(__file__)), totals=counts,
                negative_checks=negative(run, catalog, flags, data), conditional=grouped, roles=bound,
                status="Same in-memory contacts and accepted server damage; no native condition or DPS claim.")


def main():
    args = argparse.ArgumentParser(description="Require a complete skill-contact and damage path.")
    args.add_argument("build")
    args.add_argument("tag")
    options = args.parse_args()
    require(re.fullmatch(r"combat-build-\d{2}", options.build)
            and re.fullmatch(r"combat-minute\d{2}", options.tag), "invalid local build or test")
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    work = root / "runs/social" / options.tag
    require(work.resolve(strict=True) == work and root / "server/tools" == Path(__file__).resolve().parent,
            "unexpected process directory")
    sys.path.insert(0, str(root / "server/server-source/tools"))
    print(json.dumps(verify(root, work, options.build), indent=2, ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    main()
