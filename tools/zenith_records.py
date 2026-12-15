# 【模块职责】逐项重算性能、属性、因果、验收回执，不接受人工填入的通过标志。
# 【上游入口与下游输出】十锁门禁传入冻结的子回执，返回缺证、格式错误或可核验的定量结果。
# 【线程模型与不变量】纯函数；空集合、重复进程、未匹配的样本或数据漂移均失败。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增指标须同步改生产采样、阈值和负对照，运行 tools/test_zenith_gates.py。

from collections import Counter
import statistics


PERFORMANCE = ("lookup", "physics", "water", "aoi", "wal", "dsp", "ktssr")
PROPERTIES = (
    "damage", "enhance", "trade", "auction", "shop", "disassembly",
    "rewind", "freeze", "slice", "touch",
)
EFFECTS = (
    "combat", "buff", "cooldown", "skill", "intrusion", "transform",
    "growth", "inventory", "trade", "quest", "partner", "pet",
)


def verdict(passed, **details):
    return dict(passed=bool(passed), **details)


def categories(records, required, check):
    observed = {}
    for name in required:
        if name not in records:
            observed[name] = verdict(False, reason="NO_RECORD")
        else:
            observed[name] = check(records[name])
    return verdict(all(v["passed"] for v in observed.values()), categories=observed)


def quantiles(values):
    data = sorted(values)
    return {str(p): data[(len(data) * p - 1) // 100] for p in (50, 95, 99, 100)}


def timing(runs):
    process_keys = set()
    raw = []
    for run in runs:
        pid = run["pid"]
        samples = run["samples_ns"]
        if type(pid) is not int or pid <= 0 or pid in process_keys or not samples:
            return verdict(False, reason="INVALID_PROCESS_OR_SAMPLES")
        if not all(type(v) is int and v > 0 for v in samples):
            return verdict(False, reason="INVALID_TIMER")
        process_keys.add(pid)
        summary = quantiles(samples)
        if run.get("percentiles_ns") != summary:
            return verdict(False, reason="QUANTILE_MISMATCH")
        raw.append(summary)
    if len(process_keys) < 3:
        return verdict(False, process_count=len(process_keys))
    distribution = {}
    for key in raw[0]:
        values = [item[key] for item in raw]
        distribution[key] = [min(values), statistics.median(values), max(values)]
    return verdict(True, process_count=len(process_keys), per_run=raw, range_median_range=distribution)


def invariants(case):
    seeds = case["seeds"]
    coverage = len(set(seeds))
    valid = all(type(seed) is int for seed in seeds)
    valid = valid and coverage >= 10000 and len(seeds) == case["runs"]
    errors = case["errors"]
    required = ("nonfinite", "uid_drift", "positive_cycles", "rollback_divergence", "assertions_failed")
    passed = valid and all(type(errors[k]) is int and errors[k] == 0 for k in required)
    return verdict(passed, seeds=coverage, errors=errors)


def mutation(trace):
    if not trace["unit"] or not trace["tcp"] or not trace["negative"]:
        return False
    before, expected = trace["before"], trace["expected"]
    if before == expected or not trace["request_sha256"] or not trace["engine"]:
        return False
    return (trace["unit"]["after"] == expected and trace["tcp"]["after"] == expected
            and trace["unit"]["before"] == before and trace["tcp"]["before"] == before
            and trace["negative"]["after"] == before and trace["negative"]["before"] == before
            and trace["tcp"]["request_sha256"] == trace["request_sha256"])


def causal(data, candidates):
    traced = set()
    verified = set()
    missing = []
    for entry in data["traces"]:
        if mutation(entry):
            traced.add(entry["location"])
            verified.add(entry["effect"])
        else:
            missing.append(entry["location"])
    missing += sorted(candidates - traced)
    absent = sorted(set(EFFECTS) - verified)
    return verdict(not missing and not absent and not data["preference_only"], missing=missing, absent=absent)


def corpus(data):
    required = {"stages": 550, "quests": 22, "sdb": 138, "professions": 32, "formulas": 19}
    issues = {}
    for group, minimum in required.items():
        group_data = data[group]
        files = group_data["expected"]
        parsed = group_data["parsed"]
        passed = len(files) >= minimum and len(files) == len(set(files))
        if group not in {"stages", "sdb"}:
            passed = passed and len(files) == minimum
        if group == "sdb":
            passed = passed and len(files) <= 148 and group_data["sdbm_verified"] == len(files)
        if not passed or Counter(files) != Counter(parsed) or group_data["failures"] or group_data["skipped"]:
            issues[group] = len(files)
    full = data["stage_directories"] >= 37 and data["quest_list_imported"] and not data["silent_catches"]
    return verdict(not issues and full, issues=issues)


def coverage(data):
    missing = []
    by_entry = {}
    for key in ("server", "native", "cli"):
        required = set(data[key]["required"])
        reached = set(data[key]["reachable"])
        by_entry[key] = len(required)
        if not required:
            missing.append(key)
        missing.extend(sorted(required - reached))
    pillars = sorted(set(data["pillars"]))
    complete = pillars == list(range(1, 24)) and data["classes_examined"] == data["jar_class_count"] > 0
    return verdict(not missing and complete, failed=missing, sizes=by_entry)


def lint(data):
    for key in ("server", "client"):
        record = data[key]
        totals = record["after"]["total"]
        if len(totals) != 13 or any(totals.values()) or record["exit"] or record["violations"]:
            return verdict(False, repository=key)
        if record["tests"] != 8 or record["failed"] or record["missing_headers"]:
            return verdict(False, repository=key)
    pe = data["pe32"]
    required = {"launcher", "gm", "bridge"}
    if not required <= set(pe):
        return verdict(False, missing=sorted(required - set(pe)))
    return verdict(all(not p["post_xp_imports"] and p["x86"] for p in pe.values()))


def clean(data):
    names = {f"GV-{i:02d}" for i in range(1, 147)} | {f"EO-{i:02d}" for i in range(1, 16)}
    gates = data["checks"]
    missing = names - set(gates)
    failures = []
    for key in names & set(gates):
        gate = gates[key]
        if gate["exit"] != 0 or not gate["measured"] or not gate["evidence_hashes"]:
            failures.append(key)
    targets = {"server", "native", "bridge", "launcher", "gm", "dxil", "spirv", "msl", "essl"}
    rebuilt = data["empty_before"] and targets <= set(data["rebuilt"])
    return verdict(rebuilt and not missing and not failures, missing=sorted(missing), failed=sorted(failures))


def rollback(data):
    stock, after = data["before"], data["after"]
    names = set(stock)
    proof = len(data["stock_binaries"]) == len(set(data["stock_binaries"])) == 22
    proof = proof and set(data["stock_binaries"]) <= names and data["player_db"] in names
    proof = proof and bool(data["resources"]) and set(data["resources"]) <= names
    elapsed = data["rollback_ns"]
    valid = type(elapsed) is int and 0 < elapsed < 1_000_000_000
    changed = data["installed"] != stock and data["installed"] == data["expected_installed"]
    return verdict(valid and proof and changed and stock == after, files=len(stock), rollback_ns=elapsed)
