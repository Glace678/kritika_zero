# 【模块职责】按原 XML 分别推导旧逻辑的真实失败、修正后可写目标及旧错行拒绝，不把预测当实测。
# 【上游入口与下游输出】zenith_quest_npc_scope.py 传入各次 JVM 原日志和有序库存前后状态，逐行独立断言。
# 【线程模型与不变量】纯计算；空目标不得补造、旧重复行不得丢失或合并，未确认限定关不得匹配。
# 【安全修改指南（供人类与轻量 AI 阅读）】表形状更新先重看指定任务及源条件；拒绝用个别任务号或总数替代校验。

from copy import deepcopy

from zenith_quest_summon import compare
from zenith_quest_deltas import identical, require


def blocker(key, data, rows):
    for goal in data["goals"]:
        if goal["tag"] == "empty":
            require(data["rootTag"] == "empty" and not data["root"], "Unexpected explicit fallback")
            return "ApprovedStages"
        if goal["kind"] == "Id" and any(row[:3] == (key, "Id", goal["target"]) for row in rows):
            return "NpcConditionType"
    return ""


def predictions(chosen, before, step, corrected):
    expected = {row[:3]: row for row in before}
    failures = []
    for key, data in chosen.items():
        if corrected and blocker(key, data, before):
            continue
        for goal in data["goals"]:
            kind, stage = goal["kind"], goal["stage"]
            if corrected or step == "legacy":
                stage = stage or data["root"]
                if not stage:
                    require(not corrected and goal["tag"] == "empty", "Unexpected null case")
                    failures.extend((key, attempt) for attempt in (1, 2))
                    continue
            if corrected or step == "runtime":
                kind = kind.upper()
            point = (key, kind, goal["target"])
            required = goal["count"]
            expected.setdefault(point, (*point, required, required, stage))
    return sorted(expected.values()), failures


def matches(rows, key, target, stage):
    for quest, kind, npc, _, left, allowed in rows:
        if (quest, kind, npc) != (key, "ID", target):
            continue
        if left and (not allowed or stage in allowed.split("|")):
            return True
    return False


def probes(chosen, rows, enums, corrected):
    preferred = {goal["stage"] or data["root"] for data in chosen.values() for goal in data["goals"]}
    stages = sorted(preferred - {""})
    queries = []
    for key, data in sorted(chosen.items()):
        wire = enums[data["difficulty"]]
        for ordinal, goal in enumerate(data["goals"]):
            stage = goal["stage"] or data["root"] or stages[0]
            other = next(item for item in stages if item != stage)
            target = goal["target"]
            primary = matches(rows, key, target, stage)
            second = matches(rows, key, target, other)
            if corrected:
                primary = primary and not blocker(key, data, rows)
                second = False
            queries.append(dict(probe=key, ordinal=ordinal, wire=wire, wrong=False, primary=primary, other=second))
    return queries


def diagnostics(chosen, rows, step):
    findings = []
    refusals = []
    if step not in ("available", "inspect"):
        return findings, refusals
    state = "AVAILABLE" if step == "available" else "ACCEPTED"
    codes = {"ApprovedStages": "UNSUPPORTED_NPC_STAGE", "NpcConditionType": "UNVERIFIED_NPC_TYPE"}
    for key, data in sorted(chosen.items()):
        field = blocker(key, data, rows)
        if field:
            refusals.append(dict(rejected=key, state=state, field=field, decisions=5))
            if step == "inspect":
                findings.append(dict(finding=key, code=codes[field], field=field))
        elif data["root"] and any(row[0] == key and not row[5] for row in rows):
            findings.append(dict(finding=key, code="LEGACY_EMPTY_NPC_STAGE", field=data["root"]))
    return findings, refusals


def details(lines, chosen, step, rows, errors, trials):
    status, = compare.rows(lines, "phase")
    count = 0 if step == "available" else len(chosen)
    identical(status, dict(phase=step, active=count), "Wrong active count")
    wire = compare.rows(lines, "questWire")
    wanted = [] if step == "available" else sorted(chosen)
    identical([row["questWire"] for row in wire], wanted, "Missing active packet")
    failures = compare.rows(lines, "failure")
    identical([(row["failure"], row["attempt"]) for row in failures], errors, "Wrong fault")
    require(all(row["insert"] > 0 and row["sql"] & 255 == 19 for row in failures), "Unexpected SQLite failure")
    condition = "NOT NULL constraint failed: character_quest_objective.approved_stages"
    require(sum(condition in line for line in lines) == len(errors), "Missing fault origin")
    actual = compare.rows(lines, "probe")
    identical(actual, trials, "Unexpected match")
    findings, refusals = diagnostics(chosen, rows, step)
    identical(compare.rows(lines, "finding"), findings, "Wrong diagnosis")
    identical(compare.rows(lines, "rejected"), refusals, "Unsafe request")
    foreign = [{"foreign": "refused"}] if step == "inspect" else []
    identical(compare.rows(lines, "foreign"), foreign, "Wrong owner check")
    require(not any("qa-unexpected-write" in line for line in lines), "Unexpected objective mutation")
    return dict(wire=wire, failures=failures, probes=actual, findings=findings, refused=refusals)


def validate(results):
    a, b = results["freshLegacy"]["stages"], results["freshRuntime"]["stages"]
    require(a[1]["rows"] == b[1]["rows"] and len(a[1]["rows"]) == 6, "Different fresh objectives")
    require(a[1]["wire"] == b[1]["wire"], "Different fresh quest packets")
    for trial, report in results.items():
        steps = report["stages"]
        issued = [row for row in steps if row["step"] == "probe" and row["corrected"]]
        require(issued, "No candidate probes")
        for record in issued:
            require(not any(item["other"] or item["wrong"] for item in record["probes"]), "Wrong match")
        if trial.startswith("fresh"):
            require(all(row["rows"] == a[1]["rows"] for row in steps[1:]), "Fresh rows changed")
            require(all(row["wire"] == a[1]["wire"] for row in steps[1:]), "Fresh packets changed")
        else:
            original = next(row for row in steps if row["step"] == "probe" and not row["corrected"])
            require(all(step["wire"] == original["wire"] for step in steps if step["corrected"]), "Old packet")
            require(all(step["rows"] == original["rows"] for step in steps if step["corrected"]), "Old row")
    both = results["oldCollision"]["stages"]
    require(len(both[-1]["rows"]) == 8 and len(both[1]["failures"]) == 2, "Old collision not reproduced")


def controls(results):
    trials = []
    for case, key in (("freshLegacy", "rows"), ("freshRuntime", "wire"), ("oldBlank", "wire"),
                      ("oldCollision", "rows"), ("oldAlias", "rows")):
        trial = deepcopy(results)
        trial[case]["stages"][-1][key].pop()
        trials.append(trial)
    for field in ("wrong", "other"):
        trial = deepcopy(results)
        probes = trial["oldBlank"]["stages"][-3]["probes"]
        probes[0][field] = True
        trials.append(trial)
    trial = deepcopy(results)
    trial["oldCollision"]["stages"][1]["failures"].clear()
    trials.append(trial)
    for trial in trials:
        try:
            validate(trial)
        except ValueError:
            continue
        raise ValueError("Altered objective evidence accepted")
    return len(trials)



def conflict(lines, key, state):
    identical(compare.rows(lines, "conflict"), [dict(conflict=key, state=state)], "Conflict not reached")
    refused = compare.rows(lines, "rejected")
    expected = [dict(rejected=key, state=state, field="NpcConditionType", decisions=5)]
    identical(refused, expected, "Untrusted alias accepted")
    require(not compare.rows(lines, "questWire") and not compare.rows(lines, "failure"), "Unexpected output")
    return refused[0]
