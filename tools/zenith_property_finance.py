"""【模块职责】从真实账本测试日志和逐笔 CSV 重建交易、拍卖、商店、分解与强化的属性记录。
【上游入口与下游输出】读取六路 SQLite 测试、逐级保底对照和全量可售 NPC 金币报价；输出按领域拆分的证据。
【线程模型与不变量】严格核对连续事务号、回滚及退款顺序；UID 审计必须由成功完成的独立 JVM 提交。
【安全修改指南（供人类与轻量 AI 阅读）】仅涵盖回归夹具与真实金币报价，不证明黑市、跨币种或非卖品无套利。
"""
from collections import Counter, defaultdict
import csv

from zenith_property_sql import snapshot
from zenith_property_data import finite, independent, property_set, require

ACTIONS = ("trade", "sale", "auction_buy", "cash_buy", "enhance", "salvage")
MARKETS = ("auction", "cash")


def shop_edges(evidence, run):
    start = run["start"]
    root = f"prices/{start}"
    require(evidence.read(root + "/result.json") == run, "shop receipt changed")
    require(run["offers"] == run["oracle"]["offers"] > 0, "empty shop graph")
    require(run["items"] == run["oracle"]["items"] > 0, "catalogue mismatch")
    seeds = []
    total = 0
    for row in csv.DictReader(evidence.rows(root + "/trials.csv", run["raw_sha256"])):
        require(int(row["edges"]) == run["offers"] * 2, "missing real bid/ask")
        require(int(row["minimum_margin"]) == run["oracle"]["minimum_margin"] >= 0, "resale spread")
        require(int(row["integer_controls"]) == 3 and int(row["graph_controls"]) == 1, "missing controls")
        cycles = int(row["positive_cycles"])
        require(cycles >= 0, "invalid cycle count")
        total += cycles
        seeds.append(int(row["seed"]))
    require(seeds == list(range(start, start + 10000)) and run["runs"] == len(seeds), "shop plan")
    require(run["controls"] == [3 * len(seeds), len(seeds)], "control totals")
    return seeds, total


def market(evidence, jar, catalogue):
    data = evidence.read("prices/receipt.json")
    require(data["inputs"]["server"] == jar and data["catalogue_sha256"] == catalogue, "shop inputs")
    independent(data["runs"], "pid")
    seeds = []
    cycles = 0
    for run in data["runs"]:
        batch, detected = shop_edges(evidence, run)
        seeds.extend(batch)
        cycles += detected
    require(len(seeds) == len(set(seeds)), "reused graph samples")
    return dict(positive_cycles=cycles, graph_seeds=seeds, offers=data["runs"][0]["offers"])


def verify_process(evidence, root, label, summary):
    result = evidence.summary(f"{root}/{label}.log", summary["logSha256"])
    fields = set(summary) - {"elapsedProcessNs", "logSha256"}
    require(result == {field: summary[field] for field in fields}, "edited process summary")
    require(summary["elapsedProcessNs"] > 0, "empty run")


def root_error(rows, oracle):
    seen = set()
    maximum = [0.0, 0.0]
    for row in csv.DictReader(rows):
        seed = int(row["seed"])
        require(seed not in seen, "repeated PRD equation")
        seen.add(seed)
        require(0 < finite(row["probability"]) <= 1 and finite(row["slope"]) >= 0, "invalid PRD slope")
        for index, column in enumerate(("binary", "decimal")):
            error = finite(row[column])
            require(0 <= error < 1e-14, "PRD residual")
            maximum[index] = max(maximum[index], error)
    require(len(seen) == oracle["solves"] >= 10000 and oracle["rejected"] > 0, "insufficient root coverage")
    require(maximum == [oracle["maxBinary"], oracle["maxDecimal"]], "root summary")
    return maximum


def tail(rows, oracle):
    profiles = [[], []]
    seen = set()
    for line in rows[1:]:
        seed, protection, control, *levels = map(int, line.split(","))
        require(len(levels) == 30 and min(levels) >= 0 and seed not in seen, "invalid upgrade path")
        seen.add(seed)
        require(protection == max(levels[::2]) and control == max(levels[1::2]), "path maximum")
        profiles[0].append(protection)
        profiles[1].append(control)
    require(len(seen) == oracle["paths"] >= 100000, "incomplete Markov paths")
    rank = (99 * len(seen) - 1) // 100
    quantiles = [sorted(values)[rank] for values in profiles]
    require(quantiles == [oracle["p99Prd"], oracle["p99Geometric"]], "tail mismatch")
    return dict(paths=len(seen), p99=quantiles)


def linked_orders(stage, rolled, family, seed, action):
    if action == family + "_list":
        require(not rolled and not stage, "overlapping order")
        stage.append((family + "_buy", seed))
    elif action == family + "_buy":
        require(stage and stage.pop() == (action, seed), "detached purchase")
        if rolled:
            stage.append((family + "_refund", seed))
    else:
        require(not rolled and stage and stage.pop() == (action, seed), "unpaired refund")


def mutations(rows, ledger):
    prior = 0
    failures = Counter()
    seeds = defaultdict(list)
    stage = []
    for row in csv.DictReader(rows):
        action = row["action"]
        seed = int(row["seed"])
        rolled = int(row["rollback"])
        require(rolled in (0, 1) and int(row["nanos"]) >= 0, "invalid transaction")
        require(int(row["start_tx"]) == prior, "ledger gap")
        prior += 1 - rolled
        require(int(row["end_tx"]) == prior, "committed rollback")
        family = action.partition("_")[0]
        if family in MARKETS:
            require(action.partition("_")[2] in ("list", "buy", "refund"), "unknown order")
            linked_orders(stage, rolled, family, seed, action)
        else:
            require(action in ACTIONS and not stage, "unknown entry or partial order")
        if action in ACTIONS:
            failures[action] += rolled
            seeds[action].append(seed)
    require(not stage and prior == ledger["headers"] and sum(failures.values()) == ledger["rollbacks"], "ledger")
    require(ledger["assertions"] > prior and ledger["journalRows"] >= 2 * prior, "missing entry checks")
    require(ledger["journalRows"] % 2 == 0 and ledger["destroyed"] == 0, "gear loss or unpaired ledger")
    for key in ACTIONS:
        require(0 < failures[key] < len(seeds[key]), "rollback control missing")
        require(len(seeds[key]) == len(set(seeds[key])) == ledger["perAction"] >= 10000, "coverage: " + key)
    return seeds, failures


def batch(evidence, run):
    root = "finance/" + str(run["seed"])
    require(run == evidence.read(root + "/verified.json"), "ledger batch drift")
    files = run["sha256"]
    ledger = run["ledger"]
    roots = run["roots"]
    require(ledger["seed"] == roots["seed"] == run["seed"], "wrong batch")
    verify_process(evidence, root, "ZenithLedgerProperties", ledger)
    verify_process(evidence, root, "ZenithPrdOracle", roots)
    error = root_error(evidence.rows(root + "/roots.csv", files["roots.csv"]), roots)
    paths = tail(evidence.rows(root + "/chains.csv", files["chains.csv"]), roots)
    seeds, faults = mutations(evidence.rows(root + "/mutations.csv", files["mutations.csv"]), ledger)
    audit = snapshot(evidence, root, ledger)
    return seeds, faults, dict(maxima=error, audit=audit, **paths)


def collective(evidence):
    finance = evidence.read("finance/verified.json")
    evidence.raw("finance/classes.json", finance["classesSha256"])
    verify_process(evidence, "finance", "ZenithLedgerRegression", finance["regression"])
    runs = finance["runs"]
    independent([run["ledger"] for run in runs], "pid")
    independent([run["roots"] for run in runs], "pid")
    seeds = defaultdict(list)
    faults = Counter()
    profiles = []
    for run in runs:
        rows, failures, summary = batch(evidence, run)
        for key, entries in rows.items():
            seeds[key].extend(entries)
        faults.update(failures)
        profiles.append(summary)
    expected = sum(run["ledger"]["perAction"] for run in runs)
    counts = dict(assertions_failed=sum(len(seeds[key]) != expected for key in ACTIONS))
    counts["uid_drift"] = sum(p["audit"]["uid_drift"] for p in profiles)
    counts["rollback_divergence"] = abs(sum(run["ledger"]["rollbacks"] for run in runs) - sum(faults.values()))
    return seeds, faults, profiles, counts


def economic_cases(evidence, inputs):
    seeds, faults, profiles, counts = collective(evidence)
    graph = market(evidence, inputs["jar"], inputs["catalogue"])
    checks = dict(counts, positive_cycles=graph.pop("positive_cycles"))
    tests = (("trade", "trade"), ("auction", "auction_buy"), ("disassembly", "salvage"))
    result = {}
    for domain, action in tests:
        result[domain] = property_set(seeds[action], "isolated SQLite: " + action, counts, aborts=faults[action])
    limits = sum(max(p["maxima"]) >= 1e-14 for p in profiles)
    result["enhance"] = property_set(
        seeds["enhance"], "upgrade settlement and PRD paths", dict(counts, nonfinite=limits),
        aborts=faults["enhance"], profiles=profiles,
    )
    result["shop"] = property_set(
        seeds["sale"] + seeds["cash_buy"], "NPC sale and point exchange; gold price graph only",
        checks, aborts=faults["sale"] + faults["cash_buy"], **graph,
    )
    return result
