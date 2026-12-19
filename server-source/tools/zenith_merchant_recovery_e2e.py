# 【模块职责】在零玩家原版静态投影上验证普通商人出售、轮转和单机共用保险箱。
# 【上游入口与下游输出】输入冷建 JAR、只读原版投影和资源，输出三个新进程的回归回执。
# 【线程模型与不变量】每个工作进程单独一份临时库，调用真实业务服务，不发送网络帧。
# 【安全修改指南】保留初次摘要和每轮回执；不要以此宣告原版客户端 UI 或真人网络可用。
from __future__ import annotations

import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import re
import sqlite3

from zenith_salvage_recovery_e2e import CATALOG, project
from zenith_verified_practice_replay import checked, digest, need

VENDORS = ("Ep01VillageMerchant_Tanguri", "Ep01VillageMerchant_Gilbert")
ADD_TABLES = {
    "ClassInfo": "Id='WARRIOR' AND CAST(ClassType AS INTEGER)=1",
    "FixedNpcInfo": f"Id IN {VENDORS}",
    "ShopInfo": "row_id IN (94,95) AND IsCanonical=1",
}
STACK = "Event_healthpotion_1"
PROJECTED = "baeff0530c80609921a15a131c39441bdc8d788a092384ccc29536b737c101d7"


def append_static(base, dest):
    for name, where in ADD_TABLES.items():
        ddl, = base.execute("SELECT sql FROM sqlite_schema WHERE name=? AND type='table'", (name,)).fetchone()
        dest.execute(ddl)
        dest.execute("INSERT INTO " + name + " SELECT * FROM original." + name + " WHERE " + where)
    valid = "SELECT f.Id FROM FixedNpcInfo f JOIN ShopInfo s ON s.row_id=f.Shop_row_id WHERE f.Shop_table='ShopInfo'"
    need({name for name, in dest.execute(valid)} == set(VENDORS), "Original merchants do not match")
    count, = dest.execute("SELECT count(*) FROM ItemInfo WHERE Id=?", (STACK,)).fetchone()
    if not count:
        dest.execute("INSERT INTO ItemInfo SELECT * FROM original.ItemInfo WHERE Id=?", (STACK,))
    count, = dest.execute("SELECT count(*) FROM ItemInfo WHERE Id=?", (STACK,)).fetchone()
    need(count == 1, "No ordinary test stack")


def fixtures(source, target):
    need(digest(source) == CATALOG, "Wrong original static source")
    project(source, target)
    uri = source.as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(target.as_uri(), uri=True)) as dest:
        dest.execute("ATTACH DATABASE ? AS original", (uri,))
        with closing(sqlite3.connect(uri, uri=True)) as base, dest:
            append_static(base, dest)
        dest.execute("DETACH DATABASE original")
        count, = dest.execute("SELECT count(*) FROM game_character").fetchone()
        need(count == 0, "Do not use player saves")
    result = digest(target)
    need(result == PROJECTED, "Wrong compact merchant fixture")
    return result


def compile_trial(cfg):
    dst = cfg.output / "classes"
    dst.mkdir()
    source = Path(__file__).resolve().parents[1] / "src/test/java/org/jfzr/economy/MerchantRecoveryTrial.java"
    dependencies = os.pathsep.join((str(cfg.jar), str(cfg.lib / "*")))
    compiler = cfg.java_home / "bin/javac"
    checked([compiler, "--release", "21", "-encoding", "UTF-8", "-cp", dependencies,
             "-d", dst, source], cfg.output, "build")
    return os.pathsep.join((str(dst), dependencies))


def proof(cfg, label, seed, sha, classpath):
    target = cfg.output / label
    target.mkdir()
    java = cfg.java_home / "bin/java"
    switches = ["-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2", "-Djfzr.p14.salvageRecoveryVault=true"]
    raw = checked([java, *switches, "-cp", classpath, "org.jfzr.economy.MerchantRecoveryTrial",
                   seed, sha, target, cfg.resource], cfg.output, label)
    records = re.findall(r"^pid=(\d+) (.+)$", raw, re.MULTILINE)
    need(len(records) == 1 and " ERROR " not in raw, "Merchant proof did not run cleanly")
    pid, evidence = records[0]
    for fact in ("visible=16", "sales=17", "shared=64", "reopen=true", "parallel=1", "bytes=529",
                 "rotatedNativeRefused=true", "slotRefused=true", "uidRefused=true", "partialLegacy=true",
                 "capacityRefused=true", "goldRefused=true", "bothEntriesExactlyOnce=true"):
        need(fact in evidence, "Missing real proof: " + fact)
    claim = target / "test-only.db"
    need(set(target.iterdir()) == {claim} and claim.is_file() and not claim.is_symlink(), "Unexpected test files")
    found = {"pid": int(pid), "summary": evidence, "log_sha256": digest(cfg.output / (label + ".log")),
             "closed_transient_db_sha256": digest(claim)}
    claim.unlink()
    target.rmdir()
    return found


def run(cfg):
    need(cfg.jar_sha == digest(cfg.jar), "Different frozen production build")
    for source in (cfg.catalog, cfg.resource, cfg.jar):
        need(not cfg.output.is_relative_to(source.parent), "Use an isolated output directory")
    cfg.output.mkdir()
    seed = cfg.output / "projected.db"
    sha = fixtures(cfg.catalog, seed)
    cp = compile_trial(cfg)
    all_runs = [proof(cfg, f"merchant-{i}", seed, sha, cp) for i in range(1, 4)]
    need(len({row["pid"] for row in all_runs}) == 3, "Expected three independent processes")
    summary = {"scope": "real shop/repurchase/recovery transaction; no client TCP/Win11",
               "projection_sha256": sha, "server_jar_sha256": cfg.jar_sha, "runs": all_runs}
    (cfg.output / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(summary))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for path in ("catalog", "resource", "jar", "lib", "java-home", "output"):
        parser.add_argument("--" + path, type=lambda name: Path(name).resolve(), required=True)
    parser.add_argument("--jar-sha", required=True)
    run(parser.parse_args())


if __name__ == "__main__":
    main()
