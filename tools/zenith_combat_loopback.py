# 【模块职责】在新的静态空库副本上运行 32 职业 Bootstrap 合成角色回环，留存生命周期和业务回执。
# 【上游入口与下游输出】P14_ROOT、隔离构建号、全新运行名；输出 combat.json、catalog.json、回收清单。
# 【线程模型与不变量】单个 512 MiB 本机测试 JVM，最多两路进场、四路计时。错误、超时和缺失证据均保留。
# 【安全修改指南（供人类与轻量 AI 阅读）】不接受 URL、账号、外部 Jar 或数据库参数。严禁复用旧目录。
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from contextlib import closing
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import sqlite3
import sys
from threading import BoundedSemaphore

from zenith_combat_catalog import file_hash, require, static_catalog


ALERTS = (" ERROR ", "SQLITE_BUSY", "database is locked", "Connection reset", "Exception",
          "OutOfMemoryError", " WARN ")
HIT = re.compile(r"0xE776 ChangeHpResult target=(\d+) Hp=([\d.]+) \(([\d.]+)→([\d.]+)\)"
                 r" 上限=([\d.]+) 伤害=(\d+) ← .*? 被 (\d+) 命中")


def save(file, data):
    with file.open("w", encoding="utf-8") as stream:
        json.dump(data, stream, indent=2, ensure_ascii=False, allow_nan=False)
        stream.write("\n")
        stream.flush()
        os.fsync(stream.fileno())


def clone(seed, private, expected):
    require(not private.exists() and not private.is_symlink() and private.name == "test-only.db",
            "preexisting copy")
    require(not seed.is_symlink() and seed.name == "static-only.db" and file_hash(seed) == expected,
            "unverified static-only input")
    with closing(sqlite3.connect(seed.as_uri() + "?mode=ro&immutable=1", uri=True)) as src:
        with closing(sqlite3.connect(private)) as dst:
            src.backup(dst)
    return dict(source_hash=expected, bytes=private.stat().st_size, copy_hash=file_hash(private))


def cleanup(work, private):
    require(work.resolve(strict=True) == work and private == work / "test-only.db", "copy scope")
    records = []
    for suffix in ("", "-shm", "-wal", "-journal"):
        path = private.with_name(private.name + suffix)
        if path.exists():
            require(path.is_file() and not path.is_symlink() and path.stat().st_nlink == 1, "invalid copy")
            records.append(dict(name=path.name, size=path.stat().st_size, sha256=file_hash(path)))
    save(work / "copy-manifest-before-cleanup.json", records)
    for row in records:
        path = work / row["name"]
        require(not path.is_symlink() and path.is_file() and path.stat().st_size == row["size"],
                "copy changed after manifest")
        path.unlink()
    save(work / "copy-cleanup.json", dict(reclaimed_bytes=sum(r["size"] for r in records),
         files=[r["name"] for r in records], all_gone=all(not (work / r["name"]).exists() for r in records)))


def qa(root, work):
    tools = root / "server/server-source/tools"
    source = (tools / "local_qa.py").read_text(encoding="utf-8")
    # Isolate the existing QA launcher; change only the two heap bounds in its local copy.
    require(source.count("-Xmx1024m") == 1 and source.count("-Xms256m") == 1, "QA launcher changed")
    capped = source.replace("-Xmx1024m", "-Xmx512m").replace("-Xms256m", "-Xms64m")
    private = work / "qa-capped"
    private.mkdir()
    (private / "local_qa.py").write_text(capped, encoding="utf-8")
    require("local_qa" not in sys.modules, "launcher was already imported")
    sys.path[:0] = [str(private), str(tools)]
    from local_qa import LocalServer
    require(Path(sys.modules["local_qa"].__file__) == private / "local_qa.py", "launcher provenance")
    return LocalServer


def read_log(path):
    rows = path.read_text(encoding="utf-8", errors="replace").splitlines()
    rejections = [row.split("Skill request declined: ")[-1]
                  for row in rows if "Skill request declined: " in row]
    hits = []
    for line in rows:
        match = HIT.search(line)
        if match:
            actor, hp, before, after, cap, amount, serial = match.groups()
            hits.append(dict(actor=int(actor), hp=float(hp), before=float(before), after=float(after),
                             cap=float(cap), damage=int(amount), serial=int(serial),
                             digest=sha256(line.encode("utf-8")).hexdigest()))
    return dict(alerts={key: sum(key in line for line in rows) for key in ALERTS},
                hits=hits, rejections=rejections, log_sha=file_hash(path))


def run_roles(server, catalog, record, workers, path):
    from zenith_combat_journey import start_catalog, one
    record["pid"] = server.proc.pid
    roster = start_catalog(server, catalog)
    if record.get("contact_trace"):
        with (server.work / "synthetic-observer").open("x", encoding="ascii") as stamp:
            stamp.write("private-empty-roster")
    if "dual_rules" in record:
        from zenith_combat_dual import trials
        roster = trials(server, record["keys"], roster)
    if record["opening26"]:
        from zenith_combat_opening import opening
        record["roles"].append(opening(server, catalog, roster, 26))
        server.verify_log()
        return
    worker = one
    extra = ()
    if record["observe60"]:
        from zenith_combat_observe import one_minute
        worker = one_minute
        extra = (BoundedSemaphore(2),)
    with ThreadPoolExecutor(max_workers=workers) as pool:
        jobs = [pool.submit(worker, server, catalog, roster, key, *extra) for key in record["keys"]]
        for job in as_completed(jobs):
            item = job.result()
            record["roles"].append(item)
            save(path, record)
            print(item["number"], item["phase"], item.get("failure"), len(item["casts"]), flush=True)
    record["roles"].sort(key=lambda role: role["number"])
    record["roster_size"] = server.query("SELECT count(*) FROM game_character")[0][0]
    record["trials"] = server.query("SELECT count(*) FROM character_class_change")[0][0]
    server.verify_log()


def headroom(work):
    fs = os.statvfs(work)
    available = fs.f_bavail * fs.f_frsize
    memory = Path("/proc/meminfo").read_text(encoding="utf-8").splitlines()
    free = next(int(line.split()[1]) * 1024 for line in memory if line.startswith("MemAvailable:"))
    require(available >= 4608 * 1024 * 1024 and free >= 2_000_000_000, "resource margin too low")
    return dict(available_bytes=available, mem_available_bytes=free, heap_limit_mib=512, concurrent_entry_limit=2)


def run(root, work, jar, keys, workers, opening26, observe60, dual=False, trace=False, cues=False):
    local_server = qa(root, work)
    directory = Path(__file__).resolve().parent
    seed = root / "runs/static-only.db"
    private = work / "test-only.db"
    record = dict(jar=file_hash(jar), keys=keys, workers=workers, roles=[], opening26=opening26,
                  script=file_hash(directory / "zenith_combat_journey.py"),
                  source=file_hash(directory / "zenith_combat_catalog.py"), runner=file_hash(Path(__file__)))
    record["observe60"] = observe60
    if trace:
        require(observe60 and not opening26 and work.name.startswith("combat-minute"), "invalid trace mode")
        record["contact_trace"] = True
    if dual:
        require(observe60 and not opening26 and keys == [19, 20, 21], "only overlapping promotions")
        record["dual_rules"] = file_hash(directory / "zenith_combat_dual.py")
        record["dual_sources"] = file_hash(directory / "zenith_combat_paths.py")
    record["headroom"] = headroom(work)
    if observe60:
        record["observer"] = file_hash(directory / "zenith_combat_observe.py")
        record["actor_source"] = file_hash(directory / "zenith_combat_clear.py")
    if opening26 or observe60:
        record["opening_module"] = file_hash(directory / "zenith_combat_opening.py")
    instance = None
    try:
        catalog = static_catalog(root)
        save(work / "catalog.json", catalog)
        record["catalog"] = file_hash(work / "catalog.json")
        if cues:
            from zenith_combat_cues import cue_table
            require(trace and observe60, "source timing requires skill pairing")
            marks = cue_table(root, catalog)
            save(work / "cues.json", marks)
            record["cue_table"] = file_hash(work / "cues.json")
            record["cue_module"] = file_hash(directory / "zenith_combat_cues.py")
        record["seed"] = clone(seed, private, catalog["seed_sha256"])
        instance = local_server(jar, seed, root / "runtime/Resource", work, clone=False)
        with instance as server:
            if cues:
                server.practice_cues = marks
            run_roles(server, catalog, record, workers, work / "combat.json")
        record["exit"] = instance.proc.returncode
        if trace:
            output = work / "practice-contacts.tsv"
            require(output.is_file() and not output.is_symlink(), "missing completed contact journal")
            record["journal"] = file_hash(output)
        record["verified_log"] = True
    except Exception as problem:
        record["failed"] = type(problem).__name__
        raise
    finally:
        if instance and hasattr(instance, "logs") and (instance.logs / "console.log").is_file():
            record.update(read_log(instance.logs / "console.log"))
        save(work / "combat.json", record)
        if instance is None or not hasattr(instance, "proc") or instance.proc.poll() is not None:
            cleanup(work, private)
    if not opening26:
        require(all(not role.get("failure") and role.get("all_mp_match") for role in record["roles"]),
                "missing or inconsistent skill proof")
    require(not record["rejections"] and not any(value for key, value in record["alerts"].items()
                                                 if key != " WARN "), "server alerts")


def main():
    parser = argparse.ArgumentParser(description="Local-only 32-class QA, using a verified static-only copy.")
    parser.add_argument("build", help="combat-build-NN under runs/social")
    parser.add_argument("tag", help="fresh combat-<letters><NN> under runs/social")
    parser.add_argument("--workers", choices=(1, 2, 3, 4), type=int, default=2)
    parser.add_argument("--classes", nargs="+", type=int, default=list(range(1, 33)))
    parser.add_argument("--opening26", action="store_true", help="observe natural first wave for class 26 only")
    parser.add_argument("--observe60", action="store_true", help="observe the original tutorial for 60 seconds")
    parser.add_argument("--dual-trials", action="store_true", help="use the registered overlap trials only")
    parser.add_argument("--trace-contacts", action="store_true", help="inspect optional QA contact evidence")
    parser.add_argument("--source-cues", action="store_true", help="wait for unambiguous launch markers")
    args = parser.parse_args()
    require(not args.source_cues or args.trace_contacts, "source timing requires contact evidence")
    if args.trace_contacts:
        require(args.observe60 and not args.opening26 and re.fullmatch(r"combat-minute\d{2}", args.tag),
                "contact evidence requires a timed observation")
    if args.dual_trials:
        require(args.observe60 and not args.opening26 and args.classes == [19, 20, 21], "invalid overlap request")
    require(not (args.opening26 and args.observe60), "choose one mode")
    require(args.observe60 or args.workers <= 2, "extra workers only for timed windows")
    if args.opening26:
        args.classes = [26]
        args.workers = 1
    require(__debug__, "QA assertions must be enabled")
    require(re.fullmatch(r"combat-build-\d{2}", args.build) and re.fullmatch(r"combat-[a-z]+\d{2}", args.tag),
            "invalid run name")
    require(set(args.classes) <= set(range(1, 33)) and len(set(args.classes)) == len(args.classes), "roster")
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    base = root / "runs/social"
    require(root / "server/tools" == Path(__file__).resolve().parent and base.resolve(strict=True) == base,
            "requires the isolated workspace")
    jar = base / args.build / "social.jar"
    manifest = jar.with_name("jar.sha256")
    require(jar.resolve(strict=True) == jar and manifest.resolve(strict=True) == manifest, "foreign jar")
    require(manifest.read_text(encoding="utf-8").strip() == file_hash(jar) + "  social.jar", "build digest")
    work = base / args.tag
    os.umask(0o077)
    work.mkdir(mode=0o700)
    os.environ["JAVA_TOOL_OPTIONS"] = os.environ.get("JAVA_TOOL_OPTIONS", "") + " -Djfzr.castDiagnostics=true"
    if args.trace_contacts:
        os.environ["JAVA_TOOL_OPTIONS"] += " -Djfzr.qa.practiceContacts=true"
    run(root, work, jar, args.classes, args.workers, args.opening26, args.observe60,
        args.dual_trials, args.trace_contacts, args.source_cues)


if __name__ == "__main__":
    main()
