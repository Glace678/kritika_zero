"""Paired idle process test, isolated SQL databases and loopback only, Linux procfs."""

import sqlite3, contextlib
import argparse, json, os, subprocess, socket, time, tempfile
from pathlib import Path

SER = Path(__file__).resolve().parents[2]


def snapshot(pid):
    root = Path("/proc") / str(pid)
    row = (root / "stat").read_text().split(") ", 1)[1].split()
    switches = {}
    for tid in (root / "task").iterdir():
        try:
            fields = dict(x.split(":", 1) for x in (tid / "status").read_text().splitlines() if ":" in x)
            switches[tid.name] = int(fields["voluntary_ctxt_switches"])
        except FileNotFoundError:
            continue
    return (
        time.monotonic(),
        (int(row[11]) + int(row[12])) / os.sysconf("SC_CLK_TCK"),
        int(row[21]) * os.sysconf("SC_PAGESIZE") / (1 << 20),
        switches,
    )


def clone_static_catalog(source_db, work):
    # Schema plus allowlisted static definitions only: no account rows, player data, live writes, triggers or secrets.
    uri = source_db.resolve().as_uri() + "?immutable=1&mode=ro"
    with (
        contextlib.closing(sqlite3.connect(uri, uri=True)) as original,
        contextlib.closing(sqlite3.connect(work / "scratch.db", uri=True)) as target,
    ):
        query = "SELECT sql FROM sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%'"
        for (definition,) in original.execute(query):
            if definition and definition.lower().startswith("create table"):
                target.execute(definition)
        # Static native quest definitions are required by the guide migration.
        target.execute("ATTACH DATABASE ? AS shipped", (uri,))
        static = """Quest ClassInfo StageInfo locale_text gameplay_import_state promotion_local_npc
            promotion_trial_mentor promotion_default_quick_slot quest_rule_definition quest_reward_by_level
            stage_difficulty_rule stage_default_license stage_difficulty_enum class_default_equipment
            class_equip_category class_skill class_template class_frame_uid skill_level_growth_rule
            vip_effect_status vip_effect_import_state stage_combat_power_import_state
            stage_combat_power_setting stage_combat_power_critical_requirement stage_settlement_rule
            stage_settlement_import stage_settlement_policy npc_vital_import npc_vital_level npc_vital_class
            npc_vital_default npc_vital_race npc_vital_policy monster_loot_import monster_loot_rule
            monster_loot_npc monster_loot_npc_definition monster_loot_gold monster_loot_rank
            monster_loot_category role_protocol_default role_protocol_equipment_group""".split()
        for table in static:
            if target.execute(
                "SELECT 1 FROM main.sqlite_schema WHERE type='table' AND name=?", (table,)
            ).fetchone():
                target.execute(f'INSERT INTO main."{table}" SELECT * FROM shipped."{table}"')
        target.commit()


def config_loopback(work, resource):
    ports = []
    with (
        socket.socket() as world_status,
        socket.socket() as gateway,
        socket.socket() as game,
    ):
        for listener in (world_status, gateway, game):
            listener.bind(("127.0.0.1", 0))
            ports.append(listener.getsockname()[1])
    cfg = work / "local.properties"
    cfg.write_text(
        "bind.address=127.0.0.1\nport.worldstatus=%d\nport.gateway=%d\nport.game=%d\n" % tuple(ports)
        + f"db.path={work}/scratch.db\nresource.root={resource}\n",
        encoding="utf8",
    )
    return cfg


def java_options(eco):
    opts = (
        [
            "-Xms24m",
            "-Xmx192m",
            "-XX:+UseSerialGC",
            "-XX:TieredStopAtLevel=1",
            "-XX:ActiveProcessorCount=2",
            "-XX:MinHeapFreeRatio=5",
            "-XX:MaxHeapFreeRatio=20",
            "-XX:-ShrinkHeapInSteps",
            "-XX:PerfDataSamplingInterval=5000",
            "-XX:ReservedCodeCacheSize=48m",
            "-Djfzr.p9.eco=true",
            "-Dio.netty.allocator.numHeapArenas=1",
            "-Dio.netty.allocator.numDirectArenas=1",
        ]
        if eco
        else ["-Xms256m", "-Xmx1024m"]
    )
    if os.getenv("P9_DUMP_HEAP"):
        opts.append("-Djfzr.p9.heapInfo=true")
    return opts


def command_line(jar, work, cfg, opts):
    command = [
        "java",
        *opts,
        "-Djava.io.tmpdir=" + str(work),
        "-Djfzr.config=" + str(cfg),
        "-Djfzr.log.dir=" + str(work),
        "-Djfzr.control.file=" + str(work / "control.json"),
        "-cp",
        str(jar.resolve()) + os.pathsep + str(SER / "app/lib/*"),
        "org.jfzr.Bootstrap",
    ]
    return command


def warm_up(proc, work):
    deadline = time.monotonic() + 60
    while not (work / "control.json").exists():
        if proc.poll() != None or time.monotonic() > deadline:
            raise RuntimeError((work / "output").read_text(errors="replace")[-4500:])
        time.sleep(0.1)
    time.sleep(4)
    if os.getenv("P9_JCMD"):
        # Diagnostic-only runs kept separate from paired measurements.
        profile = subprocess.run(
            [os.environ["P9_JCMD"], str(proc.pid), "GC.heap_info"],
            capture_output=True,
            text=True,
            timeout=15,
        )
        print("heap_info", profile.returncode, profile.stdout, profile.stderr, flush=True)
    if os.getenv("P9_DUMP_HEAP"):
        print(
            (work / "output").read_text(errors="replace").split("P9_HEAP ")[-1][:530],
            flush=True,
        )


def sample_process(proc, duration, opts):
    before = snapshot(proc.pid)
    readings = []
    for sample in range(duration):
        time.sleep(max(0, before[0] + sample + 1 - time.monotonic()))
        readings.append(snapshot(proc.pid)[2])
    after = snapshot(proc.pid)
    delta = after[0] - before[0]
    same = before[3].keys() & after[3].keys()
    switch = sum(after[3][i] - before[3][i] for i in same)
    return dict(
        flags=opts,
        elapsed=delta,
        cpu_percent=100 * (after[1] - before[1]) / delta,
        rss_MiB=after[2],
        rss_peak_mib=max(readings),
        rss_samples=readings,
        stable_threads=len(same),
        voluntary_switches=switch,
        switch_per_second=switch / delta,
    )


def run(jar, eco, duration, resource, source_db):
    with tempfile.TemporaryDirectory() as work_name:
        work = Path(work_name)
        if source_db:
            clone_static_catalog(source_db, work)
        config = config_loopback(work, resource)
        options = java_options(eco)
        command = command_line(jar, work, config, options)
        with (work / "output").open("wb") as log:
            proc = subprocess.Popen(command, cwd=work, stdout=log, stderr=subprocess.STDOUT)
            try:
                warm_up(proc, work)
                return sample_process(proc, duration, options)
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    proc.wait(timeout=15)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--source-db", type=Path)
    p.add_argument("baseline", type=Path)
    p.add_argument("modified", type=Path)
    p.add_argument("--seconds", type=int, default=12)
    p.add_argument("--resource", type=Path, default=SER / "resource-minimal")
    p.add_argument("--out", type=Path, required=True)
    args = p.parse_args()
    result = dict(
        metric="voluntary context switches of persistent Linux threads, not hardware wake events",
        workload="three loopback listeners, fresh synthetic SQL, no session",
    )
    result["schema_plus_static_catalogs"] = bool(args.source_db)
    for key, jar, eco in [("before", args.baseline, False), ("after", args.modified, True)]:
        result[key] = run(jar, eco, args.seconds, args.resource.resolve(), args.source_db)
        print(key, result[key], flush=True)
    args.out.write_text(json.dumps(result, indent=2) + "\n")
