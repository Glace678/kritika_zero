# 【模块职责】按服务端原始有向门表核对客户端四组回放，不放行缺门、重门或延迟为零却报提前到货的样本。
# 【上游入口与下游输出】给出固定门表 SHA、静态盘点和至少三轮所有分片，逐轮报告三个分母，不充作实战帧耗时。
# 【线程模型与不变量】独立只读复算；每个进程最多演练 400 条方向，按关卡切分，不允许跨轮补齐覆盖。
# 【安全修改指南（供人类与轻量 AI 阅读）】实际门使用原始有向四元组。改时间、次序或对照条件前先跑拒绝测试。

from argparse import ArgumentParser
from collections import Counter, defaultdict
from hashlib import sha256
import json
import math
from pathlib import Path
import re
from statistics import median

from zenith_stage_asset_link import require


def unique(fields):
    result = dict(fields)
    require(len(result) == len(fields), "ambiguous field")
    return result


def read(path, limit):
    require(path.is_file() and not path.is_symlink(), "expected a regular evidence file")
    require(0 < path.stat().st_size <= limit, "evidence size")
    with path.open("rb") as f:
        data = f.read(limit + 1)
    require(0 < len(data) <= limit, "evidence changed")
    return data, sha256(data).hexdigest()


def document(path, limit=16 << 20):
    raw, digest = read(path, limit)
    return json.loads(raw, object_pairs_hook=unique), digest


def sha(value):
    require(isinstance(value, str) and re.fullmatch("[a-f0-9]{64}", value), "missing sha256")
    return value


def source(table, digest, audit):
    require(table["scope"] == "native-door-pair-suggestion-v1", "wrong table")
    require(audit["scope"] == "static directed demand, not player timings", "wrong audit")
    require(audit["table_sha256"] == sha(digest), "wrong door digest")
    require(audit["handoff_sha256"] == sha(table["handoff_sha256"]), "wrong graph")
    require(table["stages"].keys() == audit["stages"].keys(), "missing stage")
    require(audit["formal_acceptance"] is False, "not an offline audit")
    cache = audit["verified_cache"]
    require(cache["read"] > 0 and cache["unresolved_in_cache"] == 0, "incomplete catalog")
    sha(cache["ordered_sha256"])
    mapped = {}
    for name, stage in table["stages"].items():
        row = audit["stages"][name]
        require(row["directed"] == len(stage["routes"]), "route accounting")
        if row["planned_stage"] == 1:
            sha(audit["binding_sha256"][name])
            mapped[name] = stage["routes"]
        else:
            require(row["planned_stage"] == 0 and row["directed"] == 0, "unplanned route")
    require(mapped.keys() == audit["binding_sha256"].keys(), "unmatched binding")
    for key in ("terrain", "declared_keys", "all_known_and_bound", "unresolved", "planned_stage"):
        actual = sum(row[key] for row in audit["stages"].values())
        require(actual == audit["totals"][key], "static population mismatch")
    total = sum(map(len, mapped.values()))
    require(total > 0 and total == audit["totals"]["directed"] == audit["totals"]["planned"], "incomplete plan")
    return mapped


def expected(routes, session):
    groups = defaultdict(list)
    for origin, _, _, _, x, z in routes:
        groups[origin].append((x, z))
    for origin, gate, target, entrance, x, z in routes:
        if session == 1:
            yield origin, gate, target, entrance, x + 7.0, z, 0.8, 150
        elif session == 3:
            yield origin, gate, target, entrance, x, z, 0.12, 0
        else:
            doors = groups[origin]
            far = max(pair[0] for pair in doors) + 35.0
            middle = math.fsum(pair[1] for pair in doors) / len(doors)
            if session == 2:
                yield origin, gate, target, entrance, far, middle, 0.24, 150
            else:
                yield origin, gate, target, entrance, far, middle, 0.25, 0


def controls(names, routes):
    for group in range(1, 5):
        if group > 1:
            yield {"kind": "new_session"}, None
        for name in names:
            for origin, gate, dest, entry, x, z, hp, dt in expected(routes[name], group):
                yield dict(kind="open", stage=name, sector=origin), None
                yield dict(kind="observe", ms=0, x=x, z=z, hp_fraction=hp), None
                identity = (group, name, origin, gate, dest, entry)
                yield dict(kind="cross", ms=dt, gate=gate, destination=dest, entrance=entry), identity


def attest(events, crossings, names, mapped):
    rows = iter(crossings)
    for actual, pair in zip(events, controls(names, mapped), strict=True):
        fields, identity = pair
        require(fields.keys() == actual.keys(), "event shape")
        for key, value in fields.items():
            require(type(actual[key]) is type(value) and actual[key] == value, "altered control or order")
        if identity:
            row = next(rows, None)
            require(row is not None, "missing arrival")
            keys = ("session", "stage", "origin", "gate", "destination", "entrance")
            require(type(row["session"]) is int and tuple(row[k] for k in keys) == identity, "different arrival")
    require(next(rows, None) is None, "extra arrival")


def truth(row, budget):
    integers = ("required", "ready", "requests", "held_bytes", "ready_bytes", "trigger_count",
                "unresolved", "not_in_cache", "consume_ns", "proof_ns", "retire_ns", "total_handoff_ns")
    require(all(type(row[k]) is int and row[k] >= 0 for k in integers), "invalid counter")
    labels = ("prior_first_choice", "entry_ready", "declared_keys_ready", "terrain_ready")
    require(all(type(row[k]) is bool for k in labels), "invalid eligibility flag")
    require(row["required"] > 0 and row["ready"] + row["not_in_cache"] <= row["required"], "impossible count")
    require(row["ready"] <= row["requests"] and row["ready_bytes"] <= row["held_bytes"] <= budget, "over budget")
    require(bool(row["ready"]) == bool(row["ready_bytes"]), "empty delivery with bytes")
    require(not row["terrain_ready"] or row["ready"], "missing map bytes")
    require((row["ready"] == row["required"]) == row["declared_keys_ready"], "key completion mismatch")
    require(not row["declared_keys_ready"] or row["terrain_ready"], "completed demand lacking map")
    require(row["entry_ready"] == (row["declared_keys_ready"] and not row["unresolved"]), "entry mismatch")
    elapsed = row["consume_ns"] + row["proof_ns"] + row["retire_ns"]
    require(row["total_handoff_ns"] >= elapsed, "handoff time mismatch")
    require(row["trigger_count"] == int(row["session"] != 4), "signal mismatch")
    if row["session"] >= 3:
        require(row["ready"] == 0, "impossible early arrival")
    if row["session"] == 4:
        require(not row["requests"] and not row["prior_first_choice"], "incorrect no-signal work")
    empty = sha256(b"").hexdigest()
    require((sha(row["payload_sha256"]) == empty) == (row["ready"] == 0), "empty proof mismatch")


def summary(rows):
    counts = Counter()
    for row in rows:
        for key in ("ready", "required", "ready_bytes", "not_in_cache", "unresolved", "terrain_ready",
                    "declared_keys_ready", "entry_ready", "prior_first_choice"):
            counts[key] += row[key]
        counts["triggered"] += int(row["trigger_count"] > 0)
    counts["crossings"] = len(rows)
    return dict(counts)


def partition(audit, mapped, names, report, body):
    require(0 < len(names) == len(set(names)) and set(names) == report["exercise"].keys(), "wrong stage set")
    require(set(names) <= mapped.keys(), "unknown stage")
    require(report["handoff_sha256"] == audit["handoff_sha256"], "wrong handoff")
    portal = report["portal_replay"]
    require(portal["table_sha256"] == audit["table_sha256"], "different table")
    require(portal["events_sha256"] == sha256(body).hexdigest(), "input stream mismatch")
    require(portal["catalog_sha256"] == audit["verified_cache"]["ordered_sha256"], "different pack")
    require(portal["binding_sha256"] == {s: audit["binding_sha256"][s] for s in names}, "binding changed")
    require(report.get("map_source") == audit.get("map_source"), "different terrain receipt")
    require(portal["scope"] == "timed input replay, terrain and declared initial actors only", "wrong replay")
    count = sum(len(mapped[s]) for s in names)
    require(1 <= count <= 400 and portal["sessions"] == 4, "control denominator")
    require(portal["topology"]["requested_routes"] == count, "subgraph drift")
    require(portal["topology"]["directed"] == audit["totals"]["directed"], "different population")
    rows = portal["crossings"]
    require(len(rows) == count * 4, "incomplete round")
    lines = (json.loads(line, object_pairs_hook=unique) for line in body.splitlines())
    attest(lines, rows, names, mapped)
    require(type(portal["budget"]) is int and 0 < portal["budget"] <= 256 << 20, "invalid budget")
    for row in rows:
        truth(row, portal["budget"])
    unresolved_matches(rows, names, audit)
    require(summary(rows) == portal["counts"], "summary drift")
    return rows


def same_demands(rows, initial, complete):
    for row in rows:
        point = row["stage"], row["origin"], row["gate"]
        values = (row["destination"], row["entrance"], row["required"], row["not_in_cache"], row["unresolved"])
        require(initial.setdefault(point, values) == values, "per-direction requirements changed")
        if row["declared_keys_ready"]:
            proof = row["payload_sha256"], row["ready_bytes"]
            require(complete.setdefault(point, proof) == proof, "fully arrived payload changed")


def unresolved_matches(rows, names, audit):
    negatives = Counter()
    supplied = Counter()
    for r in rows:
        key = r["session"], r["stage"]
        negatives[key] += int(r["unresolved"] > 0)
        if not r["not_in_cache"]:
            supplied[key, "declared_keys"] += 1
            supplied[key, "all_known_and_bound"] += int(not r["unresolved"])
        supplied[key, "terrain"] += int(r["terrain_ready"])
    for name in names:
        count = audit["stages"][name]["unresolved"]
        for session in range(1, 5):
            key = session, name
            stage = audit["stages"][name]
            require(count == negatives[key], "unresolved stage disagreement")
            for metric in ("declared_keys", "all_known_and_bound"):
                require(supplied[key, metric] == stage[metric], "catalog mismatch")
            require(supplied[key, "terrain"] <= stage["terrain"], "more terrain than catalog")


def summarize(rows, denominator):
    require(len(rows) == 4 * denominator, "all directions required")
    groups = {}
    for session, name in enumerate(("near", "clearing", "immediate", "no_signal"), 1):
        subset = [r for r in rows if r["session"] == session]
        require(len(subset) == denominator, "population changed")
        groups[name] = summary(subset)
    positives = [r for r in rows if r["session"] in (1, 2)]
    delays = sorted(r["total_handoff_ns"] for r in positives)
    good = summary(positives)
    good["handoff_ns_p99"] = delays[(len(delays) * 99 + 99) // 100 - 1]
    good["above_95_percent"] = 100 * good["entry_ready"] > 95 * len(positives)
    return dict(strata=groups, positive=good)


def inside(folder, token):
    path = Path(token)
    require(not path.is_absolute() and ".." not in path.parts, "not a relative link")
    selected = folder / path
    require(selected.resolve(strict=True) == selected and selected.is_relative_to(folder), "alias")
    return selected


def round_trip(folder, batches, mapped, audit, seen, demands, arrivals, budgets):
    stages = set()
    rows, refs = [], []
    for group in batches:
        names = group["stages"]
        require(stages.isdisjoint(names), "duplicate stages across batches")
        report, identity = document(inside(folder, group["report"]))
        require(identity not in seen, "duplicate replay receipt")
        seen.add(identity)
        raw, events = read(inside(folder, group["events"]), 8 << 20)
        rows.extend(partition(audit, mapped, names, report, raw))
        budgets.add(report["portal_replay"]["budget"])
        require(len(budgets) == 1, "changed working set budget")
        refs.append(dict(report_sha256=identity, events_sha256=events))
        stages.update(names)
    require(stages == mapped.keys(), "missing stage partition")
    same_demands(rows, demands, arrivals)
    return dict(summarize(rows, audit["totals"]["directed"]), batches=refs)


def verify(table_path, expected_digest, audit_path, paths):
    table, digest = document(table_path)
    require(digest == sha(expected_digest), "wrong source")
    audit, audit_digest = document(audit_path)
    mapped = source(table, digest, audit)
    plans, plan_id = document(paths, 2 << 20)
    seen = set()
    folder = paths.resolve().parent
    demands, arrivals, budgets = {}, {}, set()
    rounds = [round_trip(folder, p, mapped, audit, seen, demands, arrivals, budgets) for p in plans["rounds"]]
    require(len(rounds) >= 3, "three full repetitions required")
    require(len(demands) == audit["totals"]["directed"], "ambiguous door identity")
    counts = [r["positive"]["entry_ready"] for r in rounds]
    return dict(scope="paced control events only, not recorded players or rendering",
                formal_acceptance=False, table_sha256=digest, audit_sha256=audit_digest, plan_sha256=plan_id,
                repeated_reports=len(seen), rounds=rounds, positive_ready_counts=counts,
                budget=next(iter(budgets)), distinct_routes=len(demands), ever_fully_arrived=len(arrivals),
                median=median(counts), minimum=min(counts), maximum=max(counts),
                each_above_target=all(r["positive"]["above_95_percent"] for r in rounds))


if __name__ == "__main__":
    parser = ArgumentParser()
    parser.add_argument("--table", type=Path, required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--audit", type=Path, required=True)
    parser.add_argument("--plan", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    result = verify(args.table, args.sha256, args.audit, args.plan)
    with args.output.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, sort_keys=True)
    raise SystemExit(int(not result["each_above_target"]))
