"""【模块职责】独立抽取只读静态报价，复核正式 DAO 的报价行、最大回售价及价格图结果。
【上游入口与下游输出】输入静态 SQLite、其 SHA-256 和刚构建的服务端 JAR，输出三轮独立进程回执与逐种子 CSV。
【线程模型与不变量】不访问账号、存档或私有列；每轮仅临时拷贝两张表的必要列，进程退出后销毁投影。
【安全修改指南（供人类与轻量 AI 阅读）】仅验证游戏内金币固定商店。不覆盖非金币兑换、制作链或玩家市场。
"""
import argparse
from contextlib import closing
import csv
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parents[1]
NAME = "ZenithShopNetworkProperties"
CLASS = "org.jfzr.economy.zenith." + NAME
SOURCE = ROOT / "src/test/java/org/jfzr/economy/zenith" / (NAME + ".java")
COUNT = 10000
TABLES = {
    "SellItem": "row_id, Id, OutputItemId, Price_Gold, OutputItemStackCount",
    "ItemInfo": "Id, SellPrice, CanSellTotheShop",
}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def save(path, data):
    with path.open("x", encoding="utf-8") as stream:
        json.dump(data, stream, sort_keys=True, ensure_ascii=False, indent=2, allow_nan=False)
        stream.write("\n")


def sql_projection(snapshot, destination):
    with closing(sqlite3.connect(destination, uri=True)) as db:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA temp_store=MEMORY")
        db.execute("ATTACH DATABASE ? AS static", (snapshot.as_uri() + "?mode=ro&immutable=1",))
        for table, fields in TABLES.items():
            result = db.execute("SELECT type FROM static.sqlite_master WHERE name=?", (table,)).fetchone()
            require(result == ("table",), "missing physical input table")
            db.execute(f"CREATE TABLE {table} AS SELECT {fields} FROM static.{table}")
        db.commit()
        db.execute("DETACH DATABASE static")
        return oracle(db)


def sale(value, flag):
    if str(flag).strip().casefold() in {"0", "false", "no"}:
        return 0
    if value is None or not str(value).strip():
        return 0
    amount = float(value)
    require(math.isfinite(amount) and abs(amount) < 2 ** 53, "unrepresentable price")
    return int(amount)


def oracle(db):
    items = {}
    for key, price, flag in db.execute("SELECT Id, SellPrice, CanSellTotheShop FROM ItemInfo"):
        items.setdefault(key, []).append((price, flag))
    offers = []
    stock = 0
    gold = 0
    query = "SELECT OutputItemId, CAST(Price_Gold AS INTEGER), CAST(OutputItemStackCount AS INTEGER) FROM SellItem"
    for key, buy, stack in db.execute(query):
        stock += 1
        if not key or not buy or buy <= 0:
            continue
        gold += 1
        for value, flag in items.get(key, ()):
            price = sale(value, flag)
            if price > 0:
                offers.append((key, buy, max(1, stack or 1), price))
    require(offers and stock >= gold, "no executable resale edge")
    return summary(offers, stock, gold)


def summary(offers, stock, gold):
    resale = {}
    rows = []
    for key, buy, stack, price in offers:
        resale[key] = max(price, resale.get(key, 0))
        text = f"{key}\t{buy}\t{stack}\t{price}"
        rows.append(hashlib.sha256(text.encode("utf-8")).hexdigest())
    margin = min(buy - stack * resale[key] for key, buy, stack, _ in offers)
    require(margin >= 0, "positive cycle in projected sale prices")
    joined = "\n".join(sorted(rows)).encode("ascii")
    return dict(stock=stock, gold=gold, offers=len(rows), items=len(resale),
                digest=hashlib.sha256(joined).hexdigest(), minimum_margin=margin)


def check_results(trials, market, start):
    with trials.open("r", encoding="ascii", newline="") as stream:
        rows = csv.DictReader(stream)
        seen = set()
        totals = [0, 0]
        for row in rows:
            seed = int(row["seed"])
            require(start <= seed < start + COUNT and seed not in seen, "missing or repeated seed")
            seen.add(seed)
            require(int(row["edges"]) == market["offers"] * 2, "unaccounted bid or ask")
            require(int(row["minimum_margin"]) == market["minimum_margin"], "wrong minimum margin")
            require(int(row["positive_cycles"]) == 0, "real positive cycle")
            checks = [int(row["integer_controls"]), int(row["graph_controls"])]
            require(checks == [3, 1], "missing positive control")
            totals[0] += checks[0]
            totals[1] += checks[1]
        require(len(seen) == COUNT, "insufficient seeds")
    return dict(start=start, count=len(seen), controls=totals, raw_sha256=digest(trials))


def verify_process(options, cp, start):
    out = options.output / str(start)
    out.mkdir()
    with TemporaryDirectory(dir=out) as tmp:
        room = Path(tmp)
        market = sql_projection(options.catalogue, room / "projection.db")
        cmd = ["java", "-Xms64m", "-Xmx384m", "-Djava.io.tmpdir=" + tmp, "-Djfzr.log.dir=" + tmp,
               "--enable-native-access=ALL-UNNAMED", "-cp", cp, CLASS, str(start), str(COUNT), market["digest"]]
        with (out / "run.log").open("xb") as stream:
            subprocess.run(cmd, cwd=room, check=True, stdout=stream, stderr=subprocess.STDOUT)
        data = (out / "run.log").read_text(encoding="utf-8").splitlines()
        reports = [json.loads(row) for row in data if row.startswith("{")]
        require(len(reports) == 1 and reports[0]["runs"] == COUNT, "missing process receipt")
        result = reports[0]
        require(result["offers"] == market["offers"] and result["items"] == market["items"], "catalogue mismatch")
        trials = out / "trials.csv"
        (room / trials.name).rename(trials)
        result.update(check_results(trials, market, start), oracle=market)
    save(out / "result.json", result)
    return result


def run(options):
    require(not options.output.is_relative_to(ROOT.parent), "output must be external")
    require(not options.output.is_relative_to(options.lib), "output must not change classpath")
    require(not options.catalogue.is_symlink() and not options.jar.is_symlink(), "ambiguous input")
    require(digest(options.catalogue) == options.sha256, "static snapshot hash mismatch")
    require(not any(Path(str(options.catalogue) + suffix).exists() for suffix in ("-wal", "-journal")), "live DB")
    options.output.mkdir(parents=True)
    classes = options.output / "classes"
    classes.mkdir()
    temp = options.output / "temp"
    temp.mkdir()
    classpath = os.pathsep.join(map(str, [classes, options.jar, options.lib / "*"]))
    paths = {"server": options.jar, "source": SOURCE, "driver": Path(__file__)}
    inputs = {key: digest(path) for key, path in paths.items()}
    with (options.output / "build.log").open("xb") as stream:
        javac = ["javac", "-J-Xmx384m", "-J-Djava.io.tmpdir=" + str(temp), "--release", "21",
                 "-encoding", "UTF-8", "-cp", classpath, "-d", str(classes), str(SOURCE)]
        subprocess.run(javac, cwd=temp, stdout=stream, stderr=subprocess.STDOUT, check=True)
    runs = [verify_process(options, classpath, start) for start in (901001, 921001, 941001)]
    require(len({run["pid"] for run in runs}) == 3, "missing cold processes")
    require(all(digest(paths[key]) == sha for key, sha in inputs.items()), "changed input")
    require(digest(options.catalogue) == options.sha256, "snapshot changed")
    result = dict(scope="gold NPC shops only, not an all-economy claim", inputs=inputs,
                  catalogue_sha256=options.sha256, runs=runs, formal_acceptance=False)
    save(options.output / "receipt.json", result)
    print(json.dumps(result, allow_nan=False))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--catalogue", required=True, type=Path)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--lib", type=Path, default=ROOT.parent / "app/lib")
    options = parser.parse_args()
    options.lib = options.lib.resolve()
    require(options.lib.is_dir(), "missing runtime dependencies")
    options.catalogue = options.catalogue.absolute()
    options.jar = options.jar.absolute()
    options.output = options.output.resolve()
    require(shutil.disk_usage(options.output.parent).free > 256 * 1024 ** 2, "insufficient disk")
    run(options)


if __name__ == "__main__":
    main()
