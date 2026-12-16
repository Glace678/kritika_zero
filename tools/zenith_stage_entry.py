# 【模块职责】用无玩家种子复验数据库原查、入场帧、索引和关闭连接后的固定扇区读取。
# 【上游入口与下游输出】输入静态种子、编译 JAR、资源目录；输出原始计时及每轮分布，不给整条登录链评分。
# 【线程模型与不变量】逐进程建立全新目录。仅使用完整静态种子的私有副本，不跳过迁移或角色表空库检查。
# 【安全修改指南（供人类与轻量 AI 阅读）】不可指定存档库或已存在的输出目录。不要将静态帧耗时写成整局的过图时延。

import argparse
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile

from zenith_records import quantiles, timing
from zenith_stages_room import create_fixture

ROOT = Path(__file__).resolve().parents[1]
TESTS = ROOT / "server-source/src/test/java/org/jfzr/game"
STATIC = "org.jfzr.game.StageEntryIndexRegression"
FRAMES = "org.jfzr.game.StageEntryFramesRegression"
LICENSE = "org.jfzr.game.ZenithLicenseBoundary"
SERIES = {
    "original": 128, "sql_scaled_fresh": 256, "sql_fixed_fresh": 256,
    "sql_emit": 64, "sql_admit_emit": 64,
    "warm_scaled_fresh": 256, "warm_fixed_fresh": 256,
    "warm_emit": 64, "warm_admit_emit": 64,
    "scaled_role": 64, "fixed_role": 64, "static": 2048,
}


def check(value, reason):
    if not value:
        raise ValueError(reason)


def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def seed_uri(path):
    check(path.name == "static-only.db" and path.is_file() and not path.is_symlink(), "static seed only")
    check(path.resolve() == path.absolute(), "use a canonical static seed")
    for suffix in ("-wal", "-shm", "-journal"):
        check(not Path(str(path) + suffix).exists(), "detached seed only")
    uri = path.resolve().as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(uri, uri=True)) as db:
        for table in ("account", "game_character", "character_quest"):
            check(db.execute("SELECT count(*) FROM " + table).fetchone() == (0,), "found nonempty character data")
    return uri


def prepare(args, work):
    target = work / "stage-entry.sqlite"
    check(not target.exists() and not target.is_symlink(), "new temporary file required")
    create_fixture(args.seed, target)
    with closing(sqlite3.connect(target)) as db:
        db.execute("CREATE TABLE stage_isolated_entry("
                   "allow_entry_test INTEGER NOT NULL CHECK(allow_entry_test=1))")
        db.execute("INSERT INTO stage_isolated_entry VALUES (1)")
        db.commit()
    return target


def check_licenses(classes, libs, output, work):
    # 单独的空目录和空库，不继承角色夹具，也不从命令行接收存档路径。
    command = [
        "java", "-ea", "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2",
        "-Djava.io.tmpdir=" + str(work), "-Djfzr.log.dir=" + str(work / "logs"),
        "-cp", os.pathsep.join((str(classes), libs)), LICENSE,
    ]
    result = output / "licenses.log"
    with result.open("xb") as log:
        subprocess.run(command, cwd=work, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=60)
    receipt = lines(result, "ZENITH_LICENSE_BOUNDARY")
    check(receipt == ["ZENITH_LICENSE_BOUNDARY plain=1 netty=1"], "license coverage missing")


def execute(args, classes, libs, output, work):
    database = prepare(args, work)
    command = [
        "java", "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2", "-Djava.io.tmpdir=" + str(work),
        "-Djfzr.resource.root=" + str(args.resources.resolve(strict=True)),
        "-Djfzr.log.dir=" + str(work / "logs"), "-Djfzr.db.path=" + str(database),
        "-cp", os.pathsep.join((str(classes), libs)),
    ]
    with (output / "static.log").open("xb") as f:
        subprocess.run([*command, STATIC, str(args.seed.resolve())], check=True, cwd=work, stdout=f,
                       stderr=subprocess.STDOUT)
    with (output / "frame.log").open("xb") as f:
        subprocess.run([*command, FRAMES], check=True, cwd=work, stdout=f, stderr=subprocess.STDOUT)


def lines(path, prefix):
    rows = path.read_text(encoding="utf-8").splitlines()
    return [row for row in rows if row.startswith(prefix + " ")]


def collect(output, results):
    (index,) = lines(output / "static.log", "ENTRY_STATIC")
    (_, run, stages, sectors, time) = index.split()
    check(int(time) > 0, "missing index timing")
    (closed,) = lines(output / "frame.log", "ENTRY_CLOSED")
    fixed, random, scaled = map(int, closed.split()[1:])
    records = lines(output / "frame.log", "ENTRY_FRAME")
    check(lines(output / "frame.log", "ENTRY_SCOPED") == ["ENTRY_SCOPED 1"], "scope controls failed")
    check(len(records) == len(SERIES), "expected paired controls, including Netty")
    statements = []
    for line in lines(output / "frame.log", "ENTRY_LOOP"):
        _, label, hits = line.split()
        check(int(hits) > 0, "expected real statement reuse")
        statements.append((label, int(hits)))
    check([k for k, _ in statements] == ["sql", "warm"], "missing loop control")
    pids = set()
    for row, (label, count) in zip(records, SERIES.items(), strict=True):
        _, pid, group, data = row.split(maxsplit=3)
        samples = json.loads(data)
        check(group == label and len(samples) == count, "corrupt sample")
        pids.add(int(pid))
        results[label].append(dict(pid=int(pid), samples_ns=samples, percentiles_ns=quantiles(samples)))
    check(len(pids) == 1 and int(run) not in pids, "expected one fresh measurement process")
    return dict(license_plain=True, license_loop=True,
                index_pid=int(run), stages=int(stages), sectors=int(sectors), build_ns=int(time),
                static_pairs=fixed, random_rejected=random, no_implicit_level=scaled,
                statement_hits=dict(statements), closed_after_decision=True)


def main():
    parser = argparse.ArgumentParser()
    for key in ("seed", "jar", "resources", "output"):
        parser.add_argument("--" + key, required=True, type=Path)
    args = parser.parse_args()
    seed_uri(args.seed)
    work = args.output.resolve()
    work.mkdir(mode=0o700, parents=True, exist_ok=False)
    classes = work / "classes"
    classes.mkdir()
    libs = os.pathsep.join((str(args.jar.resolve(strict=True)), str(ROOT / "app/lib/*")))
    tests = [TESTS / (name.rsplit(".", 1)[-1] + ".java") for name in (STATIC, FRAMES, LICENSE)]
    compile_args = ["javac", "--release", "21", "-encoding", "UTF-8", "-cp", libs, "-d", str(classes)]
    with (work / "compile.log").open("xb") as log:
        subprocess.run([*compile_args, *map(str, tests)], cwd=work, check=True, stdout=log,
                       stderr=subprocess.STDOUT)
    hashes = [digest(path) for path in (args.jar, args.seed)]
    results = {key: [] for key in SERIES}
    rounds = []
    for i in range(3):
        out = work / f"trial-{i + 1}"
        out.mkdir()
        with tempfile.TemporaryDirectory(dir=out) as folder:
            check_licenses(classes, libs, out, Path(folder))
        with tempfile.TemporaryDirectory(dir=out) as folder:
            execute(args, classes, libs, out, Path(folder))
        rounds.append(collect(out, results))
        print(rounds[-1], flush=True)
    check(hashes == [digest(path) for path in (args.jar, args.seed)], "seed or code changed")
    check(len({r["index_pid"] for r in rounds}) == len(rounds), "reused verification process")
    summaries = {key: timing(records) for key, records in results.items()}
    check(all(r["passed"] for r in summaries.values()), "invalid sample record")
    report = dict(scope="static, new-run Netty role, admission and first frame; not full stage transition",
                  full_static_seed=True, formal_acceptance=False, seed_sha256=hashes[1],
                  jar_sha256=hashes[0], counts=rounds, cold_processes=results, measurements=summaries)
    with (work / "result.json").open("x", encoding="utf-8") as out:
        json.dump(report, out, sort_keys=True)
    print({k: v["range_median_range"] for k, v in summaries.items()})


if __name__ == "__main__":
    main()
