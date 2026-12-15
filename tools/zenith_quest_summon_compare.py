# 【模块职责】独立按静态原列重算逐任务摘要，分离修前空数值、特殊次数与普通目标，核实原线长与持久化诊断。
# 【上游入口与下游输出】zenith_quest_summon.py 传入冻结回执和实测日志，本模块只输出摘要及拒绝覆盖。
# 【线程模型与不变量】只读种子逐字段比较；不能依据任务号豁免，不能把计数或相同字长当成授权与召唤证据。
# 【安全修改指南（供人类与轻量 AI 阅读）】保留空串与 NULL、顺序、关卡回退及全部异常的独立校验。

from __future__ import annotations

from collections import defaultdict
import hashlib

from zenith_quest_deltas import identical, require
from zenith_quest_receipt import parse_fields
import zenith_quest_goal_cases as cases
import zenith_quest_goal_read as old
import zenith_quest_summon_fixture as fixture


def line_hash(items):
    value = hashlib.sha256()
    for item in items:
        cases.text(value, None if item is None else str(item))
    return value.hexdigest()


def level_hash(data):
    raw, preceding = data
    if not raw:
        return line_hash([None, None, preceding or ""])
    low, high = raw.strip().removeprefix("(").removesuffix(")").split(",")
    return line_hash([int(low), int(high), preceding or ""])


def row_hash(row):
    return line_hash([
        row["Id"], row["AcceptNpc"], row["CompleteNpc"], row["StageIds"], row["row_id"], row["Category"],
        row["CompleteCondition_MinimumDifficulty"], row["AcceptCondition_Classes"],
    ])


def goals_hash(goals, fallback):
    fields = [len(goals)]
    for goal in goals:
        stage = goal["ApprovedStages"] if goal["ApprovedStages"] is not None else fallback
        number = int(goal["Value"])
        fields.extend((goal["Type"], goal["Key"], number, number, stage))
    return line_hash(fields)


def projected(goals, requested):
    if requested is None:
        require(all(n["Value"] is not None for n in goals), "Unexplained NULL")
        return goals
    goal, = goals
    require(all(goal[k] is None for k in ("Value", "Type", "Key")), "Not an independent summon count")
    require(goal["ApprovedStages"] == requested["stage"], "Wrong stage")
    require(int(goal["SummonNpcHuntingCount"]) == requested["required"], "Wrong summon count")
    # Only the ordinary five-field digest is computed this way. The Java suite checks the extra typed condition.
    return [dict(goal, Value=goal["SummonNpcHuntingCount"])]


def expected(seed, definitions, plan):
    records, groups = cases.raw(seed)
    with cases.readonly(seed) as source:
        columns = ", ".join(fixture.BOUNDS)
        bounds = {idx: rest for idx, *rest in source.execute("SELECT row_id," + columns + " FROM Quest")}
    full = hashlib.sha256()
    goals = hashlib.sha256()
    counters = defaultdict(list)
    before = []
    after = []
    populated = 0
    total = 0
    for index, key in enumerate(sorted(definitions), start=1):
        record = records[key]
        raw = groups[record["row_id"]]
        cases.compare_definition(record, definitions[key])
        cases.compare_goals(definitions[key], raw)
        cases.digest_definition(full, record)
        targets = projected(raw, plan["pending"].get(key))
        cases.text(goals, key)
        cases.digest_goals(goals, record, targets, counters)
        populated += int(bool(targets))
        total += len(targets)
        row = {"questRow": index, "definition": row_hash(record), "levels": level_hash(bounds[record["row_id"]])}
        row["goals"] = goals_hash(targets, record["StageIds"])
        before.append(dict(row, goals="NULL_NUMBER") if key in plan["pending"] else row)
        after.append(row)
    summary = {"goalReads": len(after), "successful": len(after), "populated": populated,
               "objectives": total, "failed": 0}
    digest = {"goalDefinitions": full.hexdigest(), "goals": goals.hexdigest()}
    return before, after, [summary, digest]


def rows(log, marker):
    return [parse_fields(line) for line in log if line.startswith(marker + "=")]


def unchanged(old_rows, new_rows, plan):
    require(len(old_rows) == len(new_rows) > 0, "Incomplete pair")
    repaired = []
    for a, b in zip(old_rows, new_rows, strict=True):
        if a["goals"] == "NULL_NUMBER":
            require(b["goals"] != a["goals"] and dict(a, goals=b["goals"]) == b, "Unexpected repair")
            repaired.append(a["questRow"])
        else:
            identical(a, b, "Normal objective or bounds changed")
    require(len(repaired) == len(plan["pending"]), "Different failure count")
    return {"rows": len(old_rows), "unchanged": len(old_rows) - len(repaired), "typedRowNumbers": repaired,
            "beforeSha256": fixture.digest(old_rows), "afterSha256": fixture.digest(new_rows)}


def wire(logs, plan):
    before = rows(logs["before-parity"], "questWire")
    after = rows(logs["after-parity"], "questWire")
    legacy = rows(logs["legacy"], "questWire")
    expected = sorted([*plan["pending"], plan["control"]])
    require(sorted(r["questWire"] for r in before) == expected, "Missing active packet")
    require(all(r["active"] > 0 and r["plain"] > 0 for r in before), "Empty business packet")
    identical(before, after, "Changed packet size or content")
    identical(before, legacy, "Changed packet in active service")
    return before


def service(logs, plan):
    pending = plan["pending"]
    for label, state in (("fresh", "AVAILABLE"), ("legacy", "ACCEPTED")):
        refusals = [{"rejected": k, "state": state, "legacy": 2, "runtime": 3} for k in sorted(pending)]
        identical(rows(logs[label], "rejected"), refusals, "Refusal paths differ")
    new, = rows(logs["fresh"], "fresh")
    fresh = {"fresh": len(pending), "sameStageNamed": len(plan["named"]),
             "acceptedControl": plan["control"], "repeats": 1}
    identical(new, fresh, "Empty-reward control or same-stage count changed")
    saved, = rows(logs["legacy"], "legacy")
    legacy = {"legacy": len(pending), "ordinaryProbes": len(pending) * len(plan["named"]),
              "refreshes": 2, "wrongOwner": 1}
    identical(saved, legacy, "Wrong old-role or ordinary kill checks")
    reports = [dict(v, diagnosed=k) for k, v in sorted(pending.items())]
    identical(rows(logs["legacy"], "diagnosed"), reports, "Wrong owner-scoped diagnosis")
    return {"new": new, "existing": saved, "diagnoses": reports}


def verify(logs, plan, baseline, expected_rows):
    before, after, reference = expected_rows
    old_rows = rows(logs["before-parity"], "questRow")
    new_rows = rows(logs["after-parity"], "questRow")
    identical(old_rows, before, "Frozen service differs from static data")
    identical(new_rows, after, "Candidate service differs from static data")
    return {
        "previous": old.replay(logs["before-read"], baseline["observed"]),
        "current": old.replay(logs["after-read"], reference),
        "comparison": unchanged(old_rows, new_rows, plan),
        "wire": wire(logs, plan), "services": service(logs, plan),
    }


def controls(logs, plan, baseline, expected_rows):
    trials = [
        ("after-read", "failed=0", "failed=1"), ("before-read", "reproduced=true", "reproduced=false"),
        ("after-parity", "questRow=1 ", "questRow=2 "), ("after-parity", "definition=", "definition=f"),
        ("after-parity", "levels=", "levels=f"), ("after-parity", "goals=", "goals=f"),
        ("after-parity", "activeHash=", "activeHash=f"), ("after-parity", "plain=", "plain=1"),
        ("before-parity", "NULL_NUMBER", "0"), ("fresh", "runtime=3", "runtime=2"),
        ("fresh", "repeats=1", "repeats=2"), ("legacy", "wrongOwner=1", "wrongOwner=0"),
        ("legacy", "state=ACCEPTED", "state=COMPLETABLE"), ("legacy", "ordinaryProbes=", "ordinaryProbes=1"),
        ("legacy", "required=", "required=1"),
    ]
    for label, original, replacement in trials:
        probe = [line.replace(original, replacement) for line in logs[label]]
        require(probe != logs[label], "Negative control not exercised")
        try:
            verify(dict(logs, **{label: probe}), plan, baseline, expected_rows)
        except ValueError:
            continue
        raise ValueError("Changed service evidence accepted")
    return len(trials)
