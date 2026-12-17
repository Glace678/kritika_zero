"""【模块职责】对账三组独立进程的六乘区输出；重读双方每一行，并重算整数结算。
【上游入口与下游输出】zenith_impact_parity 先用独立 Python 参考逐项核验；此处复核输入、输出与进程来源。
【线程模型与不变量】只读；同一击的两个结算值、暴击布尔量及全部分量均须一致。
【安全修改指南（供人类与轻量 AI 阅读）】保持原精度，整数或分量不能用平均值代替；覆盖全部等级与标记组合。
"""
import math

from zenith_property_data import finite, independent, property_set, require


def strike(values, actor, seed):
    require(len(values) == 11 and int(values[0]) == seed, "misplaced strike")
    factors = [finite(value) for value in values[1:9]]
    chance, limit = factors[6:]
    require(0 <= chance < 0.90 and 1.5 <= limit < 2.65, "critical cap")
    critical = actor[21] < chance
    require(int(values[9]) == int(critical), "critical threshold")
    require(factors[3] == (limit if critical else 1), "critical applied twice")
    flags = int(actor[20])
    damage = math.prod(factors[:6])
    if flags & 32:
        damage *= 0.1
    if flags & 16:
        damage *= 0.01
    require(0 <= damage < 2 ** 53 and math.floor(damage) == int(values[10]), "integer settlement")
    return factors


def sample(rows, expected):
    source, java, lua = [line.split() for line in rows]
    actor = [finite(field) for field in source]
    require(len(actor) == 36 and actor[0] == expected, "missing strike input")
    require(actor[20].is_integer() and actor[1].is_integer(), "fractional flags or level")
    first = strike(java, actor, expected)
    second = strike(lua, actor, expected)
    diff = max(abs(a - b) for a, b in zip(first, second, strict=True))
    require(diff < 1e-9 and java[-2:] == lua[-2:], "combat factor or result mismatch")
    return int(actor[0]), int(actor[1]), int(actor[20]), diff


def compare_run(evidence, run):
    start = run["first"]
    files = ("samples.tsv", "java.tsv", "lua.tsv")
    data = [evidence.rows(f"impact/{start}/{key}", run["sha256"][key]) for key in files]
    results = [sample(rows, start + i) for i, rows in enumerate(zip(*data, strict=True))]
    require(len(results) == run["count"] == 10000, "incomplete damage suite")
    require({row[1] for row in results} == set(range(1, 71)), "level coverage")
    require({row[2] for row in results} == set(range(64)), "strike flag coverage")
    peak = max(row[3] for row in results)
    require(peak == max(run["java_lua_max_abs"].values()), "different cross-check")
    require(max(run["max_abs"].values()) < 1e-9, "reference discrepancy")
    return [row[0] for row in results], peak


def damage(evidence, jar):
    manifest = evidence.read("impact/result.json")
    require(manifest["inputs"]["server.jar"] == jar, "wrong damage build")
    runs = manifest["runs"]
    independent(runs, "java_pid")
    independent(runs, "lua_pid")
    require([run["first"] for run in runs] == [140001, 160001, 180001], "strike plan")
    seeds = []
    peaks = []
    for run in runs:
        group, peak = compare_run(evidence, run)
        seeds.extend(group)
        peaks.append(peak)
    expected = sum(run["count"] for run in runs)
    nonfinite = sum(not math.isfinite(peak) for peak in peaks)
    checks = dict(nonfinite=nonfinite, assertions_failed=expected - len(seeds))
    return property_set(seeds, "PvE player strike, Java/Lua/reference; no transfers", checks, peaks=peaks)
